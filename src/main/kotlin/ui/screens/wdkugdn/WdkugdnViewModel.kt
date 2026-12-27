package ui.screens.wdkugdn

import data.contract.Me7LogFileContract
import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.alphan.AlphaNDiagnostic
import domain.model.me7.Hack5120Mode
import domain.model.me7.Me7ProtectionMaps
import domain.model.optimizer.KfurlSelection
import domain.model.wdkugdn.Wdkugdn
import domain.model.wdkugdn.WdkugdnCam
import domain.model.wdkugdn.WdkugdnInputs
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
import kotlin.math.abs

/** Views of `Air Model -> Alpha-N`, each offered only when the open definition has its map. */
enum class AlphaNView { WDKUGDN, KFMSNWDK, KFWDKMSN }

/** Pending confirmation dialog of the WDKUGDN write. */
data class WdkugdnPendingWrite(
    val target: WriteTarget,
    val title: String,
    val message: String,
    val definition: TableDefinition,
    val map: Map3d
)

/**
 * Immutable UI state rendered by [WdkugdnScreen].
 *
 * Mapped from [CarSession] domain ports so the Composable never touches parsers, writers or preferences.
 */
data class WdkugdnUiState(
    val selectedView: AlphaNView = AlphaNView.WDKUGDN,
    /** The family's name for the first view's map (`WDKUGDN`, or `KFTLWS` on Motronic). */
    val wdkugdnLabel: String = "WDKUGDN",
    val availableViews: List<AlphaNView> = emptyList(),
    val binLoaded: Boolean = false,
    val hack5120: Boolean = false,
    /** The map WDKUGDN is calculated for and written to. */
    val wdkugdnPair: Pair<TableDefinition, Map3d>? = null,
    /** The table of the first view: [wdkugdnPair], or the family's own map of another name, shown read-only. */
    val labelPair: Pair<TableDefinition, Map3d>? = null,
    val kfmsnwdkPair: Pair<TableDefinition, Map3d>? = null,
    val kfwdkmsnPair: Pair<TableDefinition, Map3d>? = null,
    /** The maps the calculation needs and the definition does not have. */
    val missingMaps: List<String> = emptyList(),
    val setup: WdkugdnSetup = WdkugdnSetup.resolve(emptyList(), null, null),
    val breakpoints: List<Double> = emptyList(),
    val camColumn: String = "wnwsrm_w",
    val cam: WdkugdnCam.Result = WdkugdnCam.binDomain(emptyList(), emptyList(), "wnwsrm_w"),
    val noLogs: Boolean = true,
    val logsLoading: Boolean = false,
    val excludedLogsNote: String? = null,
    val calculation: Wdkugdn.Calculation? = null,
    val outputMap: Map3d? = null,
    /** Cells edited or pasted over [outputMap]. */
    val editedMap: Map3d? = null,
    val refusal: String? = null,
    val writeOutcome: BinWriteOutcome? = null,
    // MAF vs throttle-model diagnostic
    val alphaNLoadedLabel: String? = null,
    val alphaNLoading: Boolean = false,
    val alphaNResult: AlphaNDiagnostic.AlphaNResult? = null,
    val pendingWrite: WdkugdnPendingWrite? = null
) {
    val wdkugdnConfigured: Boolean get() = wdkugdnPair != null
    val kfwdkmsnConfigured: Boolean get() = kfwdkmsnPair != null
    val camUsed: List<Double>? get() = (calculation as? Wdkugdn.Calculation.Done)?.cam
    val activeMap: Map3d? get() = editedMap ?: outputMap

    /** There is a calculation from the logs that are picked, and it is not what the file holds. */
    val canWriteWdkugdn: Boolean get() = outputMap != null && !logsLoading && differs(wdkugdnPair, activeMap)

    /** True when the cell to be written differs from the file's by more than half a count. */
    fun differsFromFile(row: Int, col: Int): Boolean =
        wdkugdnPair?.let { cellDiffers(it, activeMap, row, col) } == true
}

/**
 * Presentation ViewModel for `Air Model -> Alpha-N`: the WDKUGDN throttle choke angle, the KFMSNWDK /
 * KFWDKMSN throttle flow maps (read-only) and the MAF vs throttle-model diagnostic — scoped to [CarSession].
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

    // Edits belong to the file and calculation they were typed over
    private var lastEditResetKey: String? = null

    private val _uiState: MutableStateFlow<WdkugdnUiState>
    val uiState: StateFlow<WdkugdnUiState>

    init {
        _uiState = MutableStateFlow(projectStateLocked(WdkugdnUiState(hack5120 = session.settings.hack5120.value)))
        uiState = _uiState.asStateFlow()

        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.calibration.state.collect { rebuildAndRefresh() }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.settings.hack5120.collect { rebuildAndRefresh() }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.settings.wdkugdnLogHeaders.collect { rebuildAndRefresh() }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.settings.plsolSettings.collect { rebuildAndRefresh() }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.settings.profileVersion.collect { rebuildAndRefresh() }
        }
    }

    fun selectView(view: AlphaNView) {
        synchronized(stateLock) {
            _uiState.update { it.copy(selectedView = view) }
        }
    }

    fun selectKfurl(definition: TableDefinition) {
        session.calibration.selectMap(CalibrationMapSlot.KFURL, definition)
        rebuildAndRefresh()
    }

    fun selectKfprg(definition: TableDefinition) {
        session.calibration.selectMap(CalibrationMapSlot.KFPRG, definition)
        rebuildAndRefresh()
    }

    fun editWdkugdn(map: Map3d) {
        synchronized(stateLock) {
            _uiState.update { prev ->
                val base = prev.outputMap ?: return@update prev
                prev.copy(editedMap = Map3d(base.xAxis.copyOf(), base.yAxis.copyOf(), map.zAxis))
            }
        }
    }

    fun resetWdkugdnEdits() {
        synchronized(stateLock) {
            _uiState.update { it.copy(editedMap = null) }
        }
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
        val map = state.activeMap ?: return
        if (!state.canWriteWdkugdn) return
        _uiState.update {
            it.copy(
                pendingWrite = WdkugdnPendingWrite(
                    target = writeTarget,
                    title = writeTarget.writeQuestion("WDKUGDN"),
                    message = "Are you sure you want to write WDKUGDN to the binary?",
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
        val outcome = session.binWriter.writeToDraft(pending.definition, pending.map, asked = pending.target)
        _uiState.update { it.copy(writeOutcome = outcome) }
        return outcome
    }

    fun clearSuccessOutcome() {
        _uiState.update {
            if (it.writeOutcome is BinWriteOutcome.Success) it.copy(writeOutcome = null) else it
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
        var launchAlphaN: Pair<List<File>, Double>? = null
        var alphaNLabel: String? = null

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

            val displacement = session.settings.plsolSettings.value.displacement
            val alphaKey = if (!activeHasLogs || activeLogSignature == null) {
                null
            } else {
                "$activeLogSignature|$profileVer|$displacement"
            }
            if (alphaKey != lastAlphaNKey) {
                lastAlphaNKey = alphaKey
                alphaNJob?.cancel()
                if (alphaKey == null) {
                    alphaNGen.incrementAndGet()
                    _uiState.update { it.copy(alphaNResult = null, alphaNLoadedLabel = null, alphaNLoading = false) }
                } else {
                    launchAlphaN = activeLogFiles.toList() to displacement
                    alphaNLabel = activeLogLabel
                }
            }

            _uiState.update { prev -> projectStateLocked(prev) }
        }

        launchWdkugdn?.let { (key, files, camColumn) -> startWdkugdnLogLoad(key, files, camColumn) }
        launchAlphaN?.let { (files, displacement) -> startAlphaNAnalysis(files, displacement, alphaNLabel) }
    }

    private fun startWdkugdnLogLoad(key: String, files: List<File>, camColumn: String) {
        val gen = wdkugdnLogGen.incrementAndGet()
        wdkugdnLogJob = viewModelScope.launch {
            val parsed = try {
                session.logs.parseWdkugdnLogs(files, camColumn)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ParsedWdkugdnLogs(refusal = e.message ?: e.javaClass.simpleName)
            }
            ensureActive()
            synchronized(stateLock) {
                if (gen != wdkugdnLogGen.get()) return@synchronized
                parsedWdkugdnLogs = parsed
                parsedWdkugdnKey = key
                _uiState.update { prev -> projectStateLocked(prev) }
            }
        }
    }

    private fun startAlphaNAnalysis(files: List<File>, displacement: Double, label: String?) {
        val gen = alphaNGen.incrementAndGet()
        _uiState.update { it.copy(alphaNLoading = true, alphaNLoadedLabel = label) }
        alphaNJob = viewModelScope.launch {
            val computed = try {
                val logData = session.logs.parseAlphaNLogs(files)
                ensureActive()
                withContext(session.dispatchers.default) {
                    // Without pvdks_w the analysis stops at MAF vs throttle model: the VE maps are VE Model's.
                    AlphaNDiagnostic.analyze(
                        logData = logData - Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER,
                        displacement = displacement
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

    /** The table of the definition called [symbol], in any of the spellings definitions give a Bosch name. */
    private fun tableNamed(
        tables: List<Pair<TableDefinition, Map3d>>,
        symbol: String
    ): Pair<TableDefinition, Map3d>? {
        val word = Regex("""(?<![A-Za-z0-9_])${Regex.escape(symbol)}(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE)
        val named = tables.filter { (d, m) ->
            m.zAxis.isNotEmpty() && !Me7ProtectionMaps.isAxisOrPointerTable(d) && word.containsMatchIn(d.tableName)
        }
        return named.firstOrNull { it.first.tableName.trim().equals(symbol, ignoreCase = true) } ?: named.firstOrNull()
    }

    private fun projectStateLocked(prev: WdkugdnUiState): WdkugdnUiState {
        val cal = session.calibration.state.value
        val hack5120 = session.settings.hack5120.value
        val camColumn = session.settings.wdkugdnLogHeaders.value.intakeCamAngle
        val label = session.ecuModule.workflow.nomenclature.wdkugdnLabel

        val wdkugdnPair = session.calibration.findMap(CalibrationMapSlot.WDKUGDN)
        val labelPair = wdkugdnPair ?: tableNamed(cal.tables, label)
        val kfmsnwdkPair = tableNamed(cal.tables, "KFMSNWDK")
        val kfwdkmsnPair = session.calibration.findMap(CalibrationMapSlot.KFWDKMSN)
        val availableViews = buildList {
            if (labelPair != null) add(AlphaNView.WDKUGDN)
            if (kfmsnwdkPair != null) add(AlphaNView.KFMSNWDK)
            if (kfwdkmsnPair != null) add(AlphaNView.KFWDKMSN)
        }
        val selectedView = prev.selectedView.takeIf { it in availableViews }
            ?: availableViews.firstOrNull() ?: AlphaNView.WDKUGDN
        val setup = WdkugdnSetup.resolve(
            cal.tables,
            session.calibration.findMap(CalibrationMapSlot.KFURL),
            session.calibration.findMap(CalibrationMapSlot.KFPRG)
        )
        val breakpoints = wdkugdnPair?.second?.xAxis?.toList().orEmpty()
        val missingMaps = buildList {
            if (setup.kfurl is KfurlSelection.NoneDefined) add("KFURL")
            if (setup.kfprg is KfurlSelection.NoneDefined) add("KFPRG")
            if (cal.tables.none { WdkugdnInputs.isNamed(it.first.tableName.trim(), "KUMSRL") }) add("KUMSRL")
            if (kfwdkmsnPair == null) add("KFWDKMSN")
        }

        val logsKey = computeWdkugdnLogsKey(session.settings.wdkugdnLogHeaders.value, session.settings.profileVersion.value)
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

        val editKey = "${cal.mapSource?.canonicalPath}|${cal.readCommit}|${cal.mapSelectionVersion}|$hack5120|$logsKey"
        val editedMap = prev.editedMap.takeIf { editKey == lastEditResetKey && outputMap != null }
        lastEditResetKey = editKey

        return prev.copy(
            selectedView = selectedView,
            wdkugdnLabel = label,
            availableViews = availableViews,
            binLoaded = cal.binLoaded,
            hack5120 = hack5120,
            wdkugdnPair = wdkugdnPair,
            labelPair = labelPair,
            kfmsnwdkPair = kfmsnwdkPair,
            kfwdkmsnPair = kfwdkmsnPair,
            missingMaps = missingMaps,
            setup = setup,
            breakpoints = breakpoints,
            camColumn = camColumn,
            cam = cam,
            noLogs = noLogs,
            logsLoading = logsLoading,
            excludedLogsNote = excludedLogsNote,
            calculation = calculation,
            outputMap = outputMap,
            editedMap = editedMap,
            refusal = refusal
        )
    }
}

private fun cellDiffers(file: Pair<TableDefinition, Map3d>, map: Map3d?, row: Int, col: Int): Boolean {
    val (def, original) = file
    val a = original.zAxis.getOrNull(row)?.getOrNull(col) ?: return false
    val b = map?.zAxis?.getOrNull(row)?.getOrNull(col) ?: return false
    return abs(a - b) > (Hack5120Mode.linearSlope(def.zAxis) ?: 1e-6) * 0.5
}

private fun differs(file: Pair<TableDefinition, Map3d>?, map: Map3d?): Boolean {
    if (file == null || map == null) return false
    return map.zAxis.indices.any { r -> map.zAxis[r].indices.any { c -> cellDiffers(file, map, r, c) } }
}
