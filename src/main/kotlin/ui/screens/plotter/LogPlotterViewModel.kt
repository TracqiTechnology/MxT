package ui.screens.plotter

import data.logs.RevisionLogStore
import data.logs.StoredLog
import data.model.EcuPlatform
import data.project.Car
import data.project.dynoProfileInForce
import data.project.revLabel
import domain.model.logplotter.*
import domain.model.optimizer.PullSegmenter.PullQuality
import domain.port.CarLogLibraryRepository.Companion.UNASSIGNED_REVISION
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
import kotlinx.coroutines.withContext
import ui.components.PlotPaneSpec
import ui.components.exportPlotterPng
import java.io.Closeable
import java.io.File
import java.util.Locale

/**
 * Immutable presentation state for [LogPlotterScreen].
 *
 * Mapped cleanly from [CarSession]'s [domain.port.LogPlotterRepository] so the Composable
 * never touches `CurrentProject` or `ProjectAccess` directly.
 */
data class LogPlotterUiState(
    val car: Car? = null,
    val otherCars: List<Car> = emptyList(),
    val logsByRevision: List<Pair<Int, List<StoredLog>>> = emptyList(),
    val availableRevisions: List<Int> = emptyList(),
    val allCarLogs: List<StoredLog> = emptyList(),
    val externalLogs: List<ExternalLogSource> = emptyList(),
    val selectedLogIds: Set<String> = emptySet(),
    val dataPanelOpen: Boolean = true,
    val setupDrawerOpen: Boolean = false,
    val activePicker: Pair<Int, Boolean>? = null,
    val exportMenuOpen: Boolean = false,
    val plotMode: PlotMode = PlotMode.WOT_PULLS,
    val activeViewPreset: PlotterPreset = PlotterPreset.DYNO,
    val userCustomizedPanes: Boolean = false,
    val xAxisSelection: PlotterXAxisSelection = PlotterXAxisSelection.Standard(PlotterXAxis.RPM),
    val units: PlotterUnits = PlotterUnits.IMPERIAL,
    val zoomRange: Pair<Double, Double>? = null,
    val statusNotice: String? = null,
    val dynoProfile: VehicleDynoProfile = VehicleDynoProfile.defaultFor(EcuPlatform.ME7),
    val pullFilter: PullFilterConfig = PullFilterConfig(),
    val etRanges: List<EtRangeSpec> = EtRangeSpec.DEFAULTS,
    val paneConfigs: List<PlotPaneConfig> = emptyList(),
    val cohorts: List<LogCohortDefinition> = emptyList(),
    val showStdBands: Boolean = true,
    val showIndividualPullsInSets: Boolean = false,
    val loadedTables: List<LogTable> = emptyList(),
    val tablesById: Map<String, LogTable> = emptyMap(),
    /** The simulated pulls opened from Simulate, which no file holds; the selected ones are among [loadedTables]. */
    val runTables: List<LogTable> = emptyList(),
    /** The pulls of a run just opened are selected once, when they are first there. */
    val selectRunPulls: Boolean = false,
    val isLoadingLogs: Boolean = false,
    val cohortTablesById: Map<String, List<LogTable>> = emptyMap(),
    val allCohortTables: List<LogTable> = emptyList(),
    val allCohortTablesById: Map<String, LogTable> = emptyMap(),
    val isLoadingCohorts: Boolean = false,
    val cohortLoadProgress: String? = null,
    val allDetectedPulls: List<PlotterWotPull> = emptyList(),
    val filteredPulls: List<PlotterWotPull> = emptyList(),
    val selectedPullIds: Set<String> = emptySet(),
    val activePulls: List<PlotterWotPull> = emptyList(),
    val cohortResults: List<AggregatedCohortResult> = emptyList(),
    val nonEmptyCohortResults: List<AggregatedCohortResult> = emptyList(),
    val cohortDeltas: List<CohortDeltaSummary> = emptyList(),
    val parameterCatalog: List<PlotParameterDescriptor> = emptyList(),
    val catalogById: Map<String, PlotParameterDescriptor> = emptyMap()
) {
    val effectiveTables: List<LogTable>
        get() = if (plotMode == PlotMode.AGGREGATE_SETS) allCohortTables else loadedTables

    /** `Revision.createdAt` by revision number: the date after a revision's label in the data panel. */
    val revisionCreatedAt: Map<Int, String>
        get() = car?.revisions?.associate { it.number to it.createdAt }.orEmpty()

    val effectiveXAxisSelection: PlotterXAxisSelection
        get() = if (plotMode == PlotMode.AGGREGATE_SETS) {
            PlotterXAxisSelection.Standard(PlotterXAxis.RPM)
        } else xAxisSelection

    val readoutPillText: String
        get() {
            val basis = if (dynoProfile.showCrankEstimate) "Crank" else "Wheel"
            val corr = when (dynoProfile.correctionStandard) {
                DynoCorrectionStandard.UNCORRECTED -> "Uncorrected"
                DynoCorrectionStandard.SAE_J1349 -> "SAE"
                DynoCorrectionStandard.STD_J607 -> "STD"
            }
            val u = if (units == PlotterUnits.IMPERIAL) "Imperial" else "Metric"
            return "$basis · $corr · $u"
        }
}

private data class LogLoadKey(
    /** Each stored log's id, content and its revision's 5120-hack mode. */
    val storedKeys: List<String>,
    val externalPaths: List<String>,
    val externalHack5120: Boolean?,
)

private data class CohortLoadKey(
    val carId: String,
    /** Scales captured for the open and comparison cars. */
    val scales: Map<String, Map<Int, Boolean>>,
    val members: List<Triple<String, Pair<Set<Int>, Set<String>>, Pair<List<String>, List<String>>>>,
    val repoChangeTick: Long
)

/**
 * Presentation ViewModel for the interactive multi-log plotter, Virtual Dyno, arbitrary ET
 * calculator, and Aggregate Cohort comparison workspace — scoped to [CarSession].
 */
class LogPlotterViewModel(
    private val session: CarSession,
    private val resolvedScales: ((Car) -> Map<Int, Boolean>)? = null,
) : Closeable {

    private val viewModelScope = CoroutineScope(
        SupervisorJob(session.scope.coroutineContext[Job]) + session.dispatchers.default
    )
    private val stateLock = Any()

    private var boundCar: Car? = null
    private var boundInitialLogId: String? = null
    private var nextPaneId: Int = 3
    private var userEditedPullSelection: Boolean = false
    /** The dyno profile as it was before the change now being typed or dragged; null when there is none. */
    private var editStart: VehicleDynoProfile? = null
    private var refusal: String? = null
    private var lastLogLoadKey: LogLoadKey? = null
    private var lastCohortLoadKey: CohortLoadKey? = null
    private var boundRunId: String? = null
    private var logLoadSeq: Long = 0L
    @Volatile
    private var cohortLoadSeq: Long = 0L
    private var logLoadJob: Job? = null
    private var cohortLoadJob: Job? = null

    private val _uiState = MutableStateFlow(LogPlotterUiState())
    val uiState: StateFlow<LogPlotterUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.plotter.changes.collect {
                refreshFromRepository()
            }
        }
    }

    /** Bind or refresh the active [car] and optional [initialLogId] requested by navigation. */
    fun bindCar(car: Car, initialLogId: String? = null, run: PlotterRun? = null) {
        val jobs: JobsToStart? = synchronized(stateLock) {
            val opened = run?.takeIf { it.carId == car.id }
            if (boundCar == car && boundInitialLogId == initialLogId && boundRunId == opened?.runId) {
                null
            } else if (boundCar == car && boundInitialLogId == initialLogId) {
                boundRunId = opened?.runId
                applyAndRecomputeLocked(car = car) { prev -> withRun(prev, opened) }
            } else {
                val carChanged = boundCar?.id != car.id
                val initialChanged = boundInitialLogId != initialLogId
                boundCar = car
                boundInitialLogId = initialLogId

                val (logsByRev, allLogs, otherCars) = readRepositorySnapshot(car)
                val availRevs = logsByRev.map { it.first }
                val defaults = computeDefaultLogIds(car, initialLogId, logsByRev, allLogs)
                val newRun = boundRunId != opened?.runId || carChanged
                boundRunId = opened?.runId

                if (carChanged) {
                    editStart = null
                    refusal = null
                    logLoadSeq++
                    cohortLoadSeq++
                    lastLogLoadKey = null
                    lastCohortLoadKey = null
                    nextPaneId = 3
                    userEditedPullSelection = false
                    val defaultCohorts = buildDefaultCohorts(availRevs)
                    val defaultProfile = session.settings.dynoProfile.value
                        ?: car.dynoProfileInForce
                    applyAndRecomputeLocked(
                        car = car,
                        forceCancelLogs = true,
                        forceCancelCohorts = true,
                    ) { prev ->
                        prev.copy(
                            car = car,
                            otherCars = otherCars,
                            logsByRevision = logsByRev,
                            availableRevisions = availRevs,
                            allCarLogs = allLogs,
                            externalLogs = emptyList(),
                            selectedLogIds = defaults,
                            userCustomizedPanes = false,
                            dynoProfile = defaultProfile,
                            paneConfigs = emptyList(),
                            cohorts = defaultCohorts,
                            loadedTables = emptyList(),
                            tablesById = emptyMap(),
                            isLoadingLogs = false,
                            cohortTablesById = emptyMap(),
                            allCohortTables = emptyList(),
                            allCohortTablesById = emptyMap(),
                            isLoadingCohorts = false,
                            cohortLoadProgress = null,
                            allDetectedPulls = emptyList(),
                            filteredPulls = emptyList(),
                            selectedPullIds = emptySet(),
                            activePulls = emptyList(),
                            cohortResults = emptyList(),
                            nonEmptyCohortResults = emptyList(),
                            cohortDeltas = emptyList(),
                            parameterCatalog = emptyList(),
                            catalogById = emptyMap(),
                            zoomRange = null,
                            activePicker = null
                        ).let { withRun(it, opened) }
                    }
                } else {
                    applyAndRecomputeLocked(car = car) { prev ->
                        val nextSelected = when {
                            initialChanged && initialLogId != null && allLogs.any { it.id == initialLogId } ->
                                setOf(initialLogId)
                            initialLogId != null && allLogs.any { it.id == initialLogId } ->
                                prev.selectedLogIds + initialLogId
                            prev.selectedLogIds.isEmpty() && defaults.isNotEmpty() ->
                                defaults
                            else -> prev.selectedLogIds
                        }
                        val next = prev.copy(
                            car = car,
                            otherCars = otherCars,
                            logsByRevision = logsByRev,
                            availableRevisions = availRevs,
                            allCarLogs = allLogs,
                            selectedLogIds = nextSelected
                        )
                        if (newRun) withRun(next, opened) else next
                    }
                }
            }
        }
        jobs?.let(::startJobs)
    }

    // ── Navigation / Workspace UI Controls ────────────────────────────────

    fun toggleDataPanel() {
        _uiState.update { it.copy(dataPanelOpen = !it.dataPanelOpen) }
    }

    fun toggleSetupDrawer() {
        _uiState.update { prev ->
            val nextOpen = !prev.setupDrawerOpen
            prev.copy(
                setupDrawerOpen = nextOpen,
                activePicker = if (nextOpen) null else prev.activePicker
            )
        }
    }

    fun dismissSetupDrawer() {
        _uiState.update { it.copy(setupDrawerOpen = false) }
    }

    fun setExportMenuOpen(open: Boolean) {
        _uiState.update { it.copy(exportMenuOpen = open) }
    }

    fun dismissStatusNotice() {
        _uiState.update { it.copy(statusNotice = null) }
    }

    fun setZoomRange(range: Pair<Double, Double>?) {
        _uiState.update { it.copy(zoomRange = range) }
    }

    internal fun selectPlotMode(mode: PlotMode) {
        mutateAndRecompute { prev ->
            val nextXAxis = when {
                mode == PlotMode.AGGREGATE_SETS -> PlotterXAxisSelection.Standard(PlotterXAxis.RPM)
                mode == PlotMode.FULL_LOG && prev.xAxisSelection == PlotterXAxisSelection.Standard(PlotterXAxis.PULL_TIME) ->
                    PlotterXAxisSelection.Standard(PlotterXAxis.TIME)
                else -> prev.xAxisSelection
            }
            prev.copy(
                plotMode = mode,
                activePicker = null,
                xAxisSelection = nextXAxis,
                zoomRange = null
            )
        }
    }

    fun selectViewPreset(preset: PlotterPreset) {
        mutateAndRecompute { prev ->
            val switchToWot = preset == PlotterPreset.DYNO && prev.plotMode == PlotMode.FULL_LOG
            val nextMode = if (switchToWot) PlotMode.WOT_PULLS else prev.plotMode
            val nextXAxis = if (switchToWot) PlotterXAxisSelection.Standard(PlotterXAxis.RPM) else prev.xAxisSelection
            val effective = if (nextMode == PlotMode.AGGREGATE_SETS) prev.allCohortTables else prev.loadedTables
            val nextPanes = if (effective.isNotEmpty()) {
                LogChannelCatalog.presetPaneConfigs(
                    preset = preset,
                    tables = effective,
                    units = prev.units,
                    showCrank = prev.dynoProfile.showCrankEstimate,
                    isAggregateSets = nextMode == PlotMode.AGGREGATE_SETS
                )
            } else prev.paneConfigs
            prev.copy(
                activeViewPreset = preset,
                userCustomizedPanes = false,
                activePicker = null,
                plotMode = nextMode,
                xAxisSelection = nextXAxis,
                paneConfigs = nextPanes,
                zoomRange = null
            )
        }
    }

    fun resetCustomPanes() {
        synchronized(stateLock) {
            _uiState.update { prev ->
                val effective = prev.effectiveTables
                val nextPanes = if (effective.isNotEmpty()) {
                    LogChannelCatalog.presetPaneConfigs(
                        preset = prev.activeViewPreset,
                        tables = effective,
                        units = prev.units,
                        showCrank = prev.dynoProfile.showCrankEstimate,
                        isAggregateSets = prev.plotMode == PlotMode.AGGREGATE_SETS
                    )
                } else prev.paneConfigs
                prev.copy(
                    userCustomizedPanes = false,
                    activePicker = null,
                    paneConfigs = nextPanes
                )
            }
        }
    }

    fun selectXAxis(selection: PlotterXAxisSelection) {
        _uiState.update { it.copy(xAxisSelection = selection, zoomRange = null) }
    }

    // ── Log & Pull Selection ──────────────────────────────────────────────

    fun toggleLog(logId: String) {
        mutateAndRecompute(onLocked = { userEditedPullSelection = false }) { prev ->
            val ticked = logId !in prev.selectedLogIds
            val next = if (ticked) prev.selectedLogIds + logId else prev.selectedLogIds - logId
            // A side of a run is ticked to be looked at, so its pull comes back into the panes with it.
            val selectRunPulls = prev.selectRunPulls || (ticked && logId.startsWith(PlotterRun.SIDE_PREFIX))
            prev.copy(selectedLogIds = next, selectRunPulls = selectRunPulls, zoomRange = null)
        }
    }

    fun loadRevisionLogs(revision: Int) {
        mutateAndRecompute { prev ->
            val ids = prev.logsByRevision.firstOrNull { it.first == revision }?.second.orEmpty().map { it.id }
            if (ids.isEmpty()) prev else prev.copy(selectedLogIds = prev.selectedLogIds + ids)
        }
    }

    fun selectAllLogs() {
        mutateAndRecompute(onLocked = { userEditedPullSelection = false }) { prev ->
            val allIds = prev.allCarLogs.map { it.id }.toSet() + prev.externalLogs.map { it.id }.toSet() + prev.runTables.map { it.id }
            prev.copy(selectedLogIds = allIds, zoomRange = null)
        }
    }

    fun clearAllLogs() {
        mutateAndRecompute { prev ->
            prev.copy(selectedLogIds = emptySet(), selectedPullIds = emptySet(), activePulls = emptyList(), zoomRange = null)
        }
    }

    fun addExternalCsvFiles(files: List<File>) {
        if (files.isEmpty()) return
        val added = files.map { f -> ExternalLogSource("ext:${f.absolutePath}", f) }
        mutateAndRecompute(onLocked = { userEditedPullSelection = false }) { prev ->
            val existingIds = prev.externalLogs.map { it.id }.toSet()
            val nextExternal = prev.externalLogs + added.filter { it.id !in existingIds }
            prev.copy(
                externalLogs = nextExternal,
                selectedLogIds = prev.selectedLogIds + added.map { it.id },
                zoomRange = null
            )
        }
    }

    fun removeExternalLog(id: String) {
        mutateAndRecompute { prev ->
            prev.copy(
                externalLogs = prev.externalLogs.filterNot { it.id == id },
                selectedLogIds = prev.selectedLogIds - id
            )
        }
    }

    fun togglePull(pullId: String) {
        mutateAndRecompute(onLocked = { userEditedPullSelection = true }) { prev ->
            val nextSelected = if (pullId in prev.selectedPullIds) prev.selectedPullIds - pullId else prev.selectedPullIds + pullId
            val nextMode = if (prev.plotMode == PlotMode.AGGREGATE_SETS) PlotMode.WOT_PULLS else prev.plotMode
            prev.copy(
                selectedPullIds = nextSelected,
                activePulls = prev.filteredPulls.filter { it.pullId in nextSelected },
                plotMode = nextMode,
                zoomRange = null
            )
        }
    }

    fun selectBestPullPerLog() {
        synchronized(stateLock) {
            userEditedPullSelection = true
            _uiState.update { prev ->
                val bestIds = prev.filteredPulls.groupBy { it.logId }.values.mapNotNull { grp ->
                    grp.sortedWith(
                        compareByDescending<PlotterWotPull> { it.quality == PullQuality.GOOD }
                            .thenByDescending { it.rpmEnd - it.rpmStart }
                    ).firstOrNull()?.pullId
                }.toSet()
                prev.copy(
                    selectedPullIds = bestIds,
                    activePulls = prev.filteredPulls.filter { it.pullId in bestIds },
                    zoomRange = null
                )
            }
        }
    }

    fun clearSelectedPulls() {
        synchronized(stateLock) {
            userEditedPullSelection = true
            _uiState.update { it.copy(selectedPullIds = emptySet(), activePulls = emptyList()) }
        }
    }

    // ── Dyno Setup, Units, Pull Filters & ET Ranges ───────────────────────

    /** A finished change, like a preset: shown and saved with the car. */
    fun updateDynoProfile(profile: VehicleDynoProfile) {
        settleDynoProfile()
        profile.unusableReason()?.let { reason ->
            _uiState.update { it.copy(statusNotice = reason) }
            return
        }
        mutateAndRecompute { it.copy(dynoProfile = profile) }
        saveDynoProfile(profile)
    }

    /**
     * A change still being typed or dragged: shown, not yet saved. Settings no car has are refused, which leaves
     * what was there before this change.
     */
    fun previewDynoProfile(profile: VehicleDynoProfile) {
        val current = _uiState.value.dynoProfile
        val start = editStart ?: current
        refusal = profile.unusableReason()
        editStart = start
        val shown = if (refusal == null) profile else start
        if (shown != current) mutateAndRecompute { it.copy(dynoProfile = shown) }
    }

    /** The change being previewed is finished: saves it. */
    fun settleDynoProfile() {
        val start = editStart ?: return
        editStart = null
        refusal?.let { reason -> _uiState.update { it.copy(statusNotice = reason) } }
        refusal = null
        val profile = _uiState.value.dynoProfile
        if (profile != start) saveDynoProfile(profile)
    }

    private fun saveDynoProfile(profile: VehicleDynoProfile) {
        runCatching { session.settings.saveDynoProfile(profile) }.onFailure { e ->
            _uiState.update { it.copy(statusNotice = "Dyno setup not saved: ${e.message}") }
        }
    }

    fun updateUnits(units: PlotterUnits) {
        mutateAndRecompute { it.copy(units = units) }
    }

    fun updatePullFilter(filter: PullFilterConfig) {
        mutateAndRecompute { it.copy(pullFilter = filter, zoomRange = null) }
    }

    fun addEtRange(spec: EtRangeSpec) {
        mutateAndRecompute { prev ->
            if (prev.etRanges.any { it.id == spec.id }) prev
            else prev.copy(etRanges = prev.etRanges + spec)
        }
    }

    fun removeEtRange(id: String) {
        mutateAndRecompute { prev ->
            prev.copy(etRanges = prev.etRanges.filterNot { it.id == id })
        }
    }

    // ── Aggregate Sets (Cohorts) ──────────────────────────────────────────

    fun setShowStdBands(show: Boolean) {
        _uiState.update { it.copy(showStdBands = show) }
    }

    fun setShowIndividualPullsInSets(show: Boolean) {
        _uiState.update { it.copy(showIndividualPullsInSets = show) }
    }

    fun addCohort() {
        val newCohortId = "set-${System.nanoTime()}"
        mutateAndRecompute { prev ->
            if (prev.cohorts.size >= 6) prev
            else {
                val nextIdx = prev.cohorts.size
                val letter = ('A' + nextIdx).toString()
                prev.copy(
                    cohorts = prev.cohorts + LogCohortDefinition(
                        id = newCohortId,
                        name = "Set $letter",
                        colorIndex = nextIdx
                    )
                )
            }
        }
    }

    fun updateCohort(updated: LogCohortDefinition) {
        mutateAndRecompute { prev ->
            prev.copy(
                cohorts = prev.cohorts.map { if (it.id == updated.id) updated else it },
                zoomRange = null
            )
        }
    }

    fun removeCohort(id: String) {
        mutateAndRecompute { prev ->
            prev.copy(
                cohorts = prev.cohorts.filterNot { it.id == id },
                zoomRange = null
            )
        }
    }

    fun addFolderToCohort(cohortId: String, folder: File) {
        if (!folder.isDirectory) return
        mutateAndRecompute { prev ->
            prev.copy(
                cohorts = prev.cohorts.map { c ->
                    if (c.id == cohortId && c.folders.none { it.absolutePath == folder.absolutePath }) {
                        c.copy(folders = c.folders + folder)
                    } else c
                }
            )
        }
    }

    fun addFilesToCohort(cohortId: String, files: List<File>) {
        if (files.isEmpty()) return
        mutateAndRecompute { prev ->
            prev.copy(
                cohorts = prev.cohorts.map { c ->
                    if (c.id == cohortId) {
                        val existing = c.files.map { it.absolutePath }.toSet()
                        c.copy(files = c.files + files.filter { it.absolutePath !in existing })
                    } else c
                }
            )
        }
    }

    // ── Multi-Pane Channel Config & Pickers ───────────────────────────────

    fun openOrToggleAxisPicker(paneIdx: Int, useRightAxis: Boolean) {
        _uiState.update { prev ->
            val target = paneIdx to useRightAxis
            prev.copy(
                setupDrawerOpen = false,
                activePicker = if (prev.activePicker == target) null else target
            )
        }
    }

    fun dismissAxisPicker() {
        _uiState.update { it.copy(activePicker = null) }
    }

    fun addPane() {
        synchronized(stateLock) {
            val current = _uiState.value
            if (current.paneConfigs.size >= 4) return
            val newPaneId = nextPaneId++
            val newIdx = current.paneConfigs.size
            _uiState.update { prev ->
                if (prev.paneConfigs.size >= 4) prev
                else prev.copy(
                    paneConfigs = prev.paneConfigs + PlotPaneConfig(paneId = newPaneId),
                    userCustomizedPanes = true,
                    activePicker = newIdx to false
                )
            }
        }
    }

    fun removePane(idx: Int) {
        synchronized(stateLock) {
            _uiState.update { prev ->
                if (prev.paneConfigs.size <= 1 || idx !in prev.paneConfigs.indices) prev
                else {
                    val nextPanes = prev.paneConfigs.filterIndexed { i, _ -> i != idx }
                    val pk = prev.activePicker
                    val nextPicker = if (pk != null && (pk.first == idx || pk.first !in nextPanes.indices)) null else pk
                    prev.copy(
                        paneConfigs = nextPanes,
                        userCustomizedPanes = true,
                        activePicker = nextPicker
                    )
                }
            }
        }
    }

    fun toggleChannelsOnAxis(paneIdx: Int, useRightAxis: Boolean, channelIds: List<String>, force: Boolean?) {
        if (channelIds.isEmpty()) return
        synchronized(stateLock) {
            _uiState.update { prev ->
                val base = if (prev.paneConfigs.isEmpty()) listOf(PlotPaneConfig(0)) else prev.paneConfigs
                if (paneIdx !in base.indices) prev
                else {
                    val nextPanes = base.mapIndexed { idx, p ->
                        if (idx != paneIdx) p
                        else {
                            val cur = if (useRightAxis) p.rightChannelIds else p.leftChannelIds
                            val allPresent = channelIds.all { it in cur }
                            val shouldAdd = force ?: !allPresent
                            val next = if (shouldAdd) {
                                (cur + channelIds).distinct()
                            } else {
                                val rm = channelIds.toSet()
                                cur.filterNot { it in rm }
                            }
                            if (useRightAxis) p.copy(rightChannelIds = next) else p.copy(leftChannelIds = next)
                        }
                    }
                    prev.copy(paneConfigs = nextPanes, userCustomizedPanes = true)
                }
            }
        }
    }

    fun handleSearchToggle(desc: PlotParameterDescriptor, target: ChannelTargetAxis) {
        val current = _uiState.value
        val existing = LogChannelCatalog.locateChannel(desc.id, current.paneConfigs)
        if (existing != null) {
            toggleChannelsOnAxis(existing.first, existing.second, listOf(desc.id), force = false)
            return
        }
        when (target) {
            ChannelTargetAxis.NewPane -> {
                synchronized(stateLock) {
                    val cur = _uiState.value
                    if (cur.paneConfigs.size < 4) {
                        val paneId = nextPaneId++
                        _uiState.update { prev ->
                            if (prev.paneConfigs.size >= 4) prev
                            else prev.copy(
                                paneConfigs = prev.paneConfigs + PlotPaneConfig(paneId = paneId, leftChannelIds = listOf(desc.id)),
                                userCustomizedPanes = true
                            )
                        }
                    }
                }
            }
            is ChannelTargetAxis.PaneAxis -> {
                toggleChannelsOnAxis(target.paneIndex, target.useRightAxis, listOf(desc.id), force = true)
            }
            ChannelTargetAxis.Auto -> {
                val auto = LogChannelCatalog.autoTargetAxis(desc, current.paneConfigs, current.catalogById)
                handleSearchToggle(desc, auto)
            }
        }
    }

    // ── Exports ───────────────────────────────────────────────────────────

    fun exportSummaryCsv(dest: File) {
        val snap = _uiState.value
        viewModelScope.launch {
            val err = withContext(session.dispatchers.io) {
                runCatching {
                    val csvText = if (snap.plotMode == PlotMode.AGGREGATE_SETS) {
                        AggregateSetAnalyzer.formatAggregateCsv(snap.nonEmptyCohortResults, snap.etRanges, snap.units)
                    } else {
                        VirtualDynoCalculator.formatPullsSummaryCsv(snap.activePulls, snap.units, snap.etRanges)
                    }
                    dest.writeText(csvText, Charsets.UTF_8)
                }.exceptionOrNull()?.message
            }
            _uiState.update {
                it.copy(statusNotice = err?.let { msg -> "Export failed: $msg" } ?: "Saved summary CSV to ${dest.name}")
            }
        }
    }

    fun exportChartPng(
        dest: File,
        panes: List<PlotPaneSpec>,
        effectiveXLabel: String,
        xUnit: String
    ) {
        val snap = _uiState.value
        val carName = snap.car?.name ?: "MxT"
        viewModelScope.launch {
            val title = "$carName — ${if (snap.plotMode == PlotMode.AGGREGATE_SETS) "Aggregate Comparison" else snap.activeViewPreset.label}"
            val subtitle = if (snap.plotMode == PlotMode.AGGREGATE_SETS) {
                snap.nonEmptyCohortResults.joinToString("  |  ") { c ->
                    val p = if (snap.units == PlotterUnits.IMPERIAL) {
                        "${fmt1(c.peakWhp?.mean ?: 0.0)} WHP"
                    } else {
                        "${fmt1((c.peakWhp?.mean ?: 0.0) * VehicleDynoProfile.HP_TO_KW)} WkW"
                    }
                    "${c.name} (n=${c.pullCount}): $p (${snap.dynoProfile.correctionStandard.label})"
                }
            } else {
                snap.activePulls.joinToString("  |  ") { p ->
                    val pwr = if (snap.units == PlotterUnits.IMPERIAL) {
                        "${fmt1(p.dyno.peakWhp)} WHP"
                    } else {
                        "${fmt1(p.dyno.peakWhp * VehicleDynoProfile.HP_TO_KW)} WkW"
                    }
                    "${p.shortLabel}: $pwr"
                }
            }
            val err = withContext(session.dispatchers.io) {
                runCatching {
                    exportPlotterPng(dest, title, subtitle, panes, effectiveXLabel, xUnit, snap.zoomRange)
                }.exceptionOrNull()?.message
            }
            _uiState.update {
                it.copy(statusNotice = err?.let { msg -> "PNG export failed: $msg" } ?: "Saved chart image to ${dest.name}")
            }
        }
    }

    override fun close() {
        settleDynoProfile()
        synchronized(stateLock) {
            boundRunId = null
            _uiState.update { withRun(it, null).copy(loadedTables = emptyList(), tablesById = emptyMap()) }
        }
        logLoadJob?.cancel()
        cohortLoadJob?.cancel()
        viewModelScope.cancel()
    }

    // ── Internal Reactive Projection & Async Loaders ──────────────────────

    private data class JobsToStart(
        val logJob: Job? = null,
        val cohortJob: Job? = null,
    )

    /**
     * [state] showing [run], or no run: both sides ticked, and with them the car's own logs of the revisions it was
     * simulated on, so that a simulated and a real pull are in the same panes.
     */
    private fun withRun(state: LogPlotterUiState, run: PlotterRun?): LogPlotterUiState {
        val real = state.selectedLogIds.filterNot { it.startsWith(PlotterRun.SIDE_PREFIX) }.toSet()
        if (run == null) {
            return state.copy(runTables = emptyList(), selectRunPulls = false, selectedLogIds = real, zoomRange = null)
        }
        val revisions = run.tables.mapNotNull { it.revision }.toSet()
        val ofTheRun = state.logsByRevision.filter { it.first in revisions }.flatMap { it.second }.map { it.id }.toSet()
        return state.copy(
            runTables = run.tables,
            selectRunPulls = true,
            selectedLogIds = ofTheRun.ifEmpty { real } + run.tables.map { it.id },
            plotMode = if (state.plotMode == PlotMode.AGGREGATE_SETS) PlotMode.WOT_PULLS else state.plotMode,
            selectedPullIds = emptySet(),
            zoomRange = null
        )
    }

    private fun startJobs(jobs: JobsToStart) {
        jobs.logJob?.start()
        jobs.cohortJob?.start()
    }

    private fun refreshFromRepository() {
        val jobs: JobsToStart? = synchronized(stateLock) {
            val car = boundCar ?: return@synchronized null
            val (logsByRev, allLogs, otherCars) = readRepositorySnapshot(car)
            val availRevs = logsByRev.map { it.first }
            val defaults = computeDefaultLogIds(car, boundInitialLogId, logsByRev, allLogs)
            applyAndRecomputeLocked(car = car) { prev ->
                val nextSelected = when {
                    boundInitialLogId != null && allLogs.any { it.id == boundInitialLogId } ->
                        prev.selectedLogIds + boundInitialLogId!!
                    prev.selectedLogIds.isEmpty() && defaults.isNotEmpty() -> defaults
                    else -> prev.selectedLogIds
                }
                prev.copy(
                    otherCars = otherCars,
                    logsByRevision = logsByRev,
                    availableRevisions = availRevs,
                    allCarLogs = allLogs,
                    selectedLogIds = nextSelected
                )
            }
        }
        jobs?.let(::startJobs)
    }

    private fun mutateAndRecompute(
        onLocked: () -> Unit = {},
        mutate: (LogPlotterUiState) -> LogPlotterUiState,
    ) {
        val jobs: JobsToStart? = synchronized(stateLock) {
            onLocked()
            val car = boundCar
            if (car == null) {
                _uiState.update(mutate)
                null
            } else {
                applyAndRecomputeLocked(car = car, mutate = mutate)
            }
        }
        jobs?.let(::startJobs)
    }

    /**
     * Atomically applies [mutate], determines whether async log/cohort IO is needed, updates
     * loading flags, recomputes derived pulls/cohorts/catalog/panes, cancels superseded jobs,
     * registers replacement lazy jobs while still holding [stateLock] (eliminating out-of-order
     * cancellation races), and commits ONE single [_uiState] snapshot.
     *
     * Must be called while holding [stateLock]. Caller starts returned lazy jobs outside the lock.
     */
    private fun applyAndRecomputeLocked(
        car: Car,
        forceCancelLogs: Boolean = false,
        forceCancelCohorts: Boolean = false,
        mutate: (LogPlotterUiState) -> LogPlotterUiState,
    ): JobsToStart {
        val preview = mutate(_uiState.value)

        // 1. Check whether selected logs need async re-loading
        val selectedStored = preview.allCarLogs.filter { it.id in preview.selectedLogIds }
        val selectedExternal = preview.externalLogs.filter { it.id in preview.selectedLogIds }
        val aggregateMode = preview.plotMode == PlotMode.AGGREGATE_SETS
        val scales = if (selectedStored.isNotEmpty() || selectedExternal.isNotEmpty() || aggregateMode) {
            resolvedScales?.invoke(car) ?: storedScales(
                car, preview.logsByRevision.map { it.first } + preview.cohorts.flatMap { it.revisions },
            )
        } else emptyMap()
        val openScale = scales[UNASSIGNED_REVISION]
        val logScalesReady = selectedStored.all { it.revision in scales } &&
            (selectedExternal.isEmpty() || openScale != null)
        val logKey = LogLoadKey(
            storedKeys = selectedStored.map { "${it.id}:${it.sha256}:${scales[it.revision]}" },
            externalPaths = selectedExternal.map { it.file.absolutePath },
            externalHack5120 = openScale.takeIf { selectedExternal.isNotEmpty() },
        )
        val hasSelectedLogs = selectedStored.isNotEmpty() || selectedExternal.isNotEmpty()
        var cancelLogs = forceCancelLogs
        var logLoadRequest: Pair<Long, Triple<List<StoredLog>, List<ExternalLogSource>, Map<Int, Boolean>>>? = null
        var clearLoadedTables = false
        var nextIsLoadingLogs: Boolean? = null
        if (logKey != lastLogLoadKey) {
            lastLogLoadKey = logKey
            val seq = ++logLoadSeq
            if (hasSelectedLogs) {
                nextIsLoadingLogs = true
                if (logScalesReady) {
                    logLoadRequest = seq to Triple(selectedStored, selectedExternal, scales)
                } else {
                    cancelLogs = true
                    clearLoadedTables = true
                }
            } else {
                cancelLogs = true
                clearLoadedTables = true
                nextIsLoadingLogs = false
            }
        }

        // 2. Check whether Aggregate Sets cohorts need async re-loading
        val repoTick = session.plotter.changes.value
        val compareCarIds = preview.cohorts.flatMap { it.otherCarIds }.toSet()
        val compareCars = if (preview.plotMode == PlotMode.AGGREGATE_SETS && compareCarIds.isNotEmpty()) {
            session.plotter.allCars().filter { it.id in compareCarIds && it.id != car.id }
        } else emptyList()
        val cohortScales = compareCars.associate { other ->
            other.id to (resolvedScales?.invoke(other) ?: storedScales(other, session.plotter.listCarLogs(other).keys))
        } + (car.id to scales)
        val cohortScalesReady = preview.cohorts.all { cohort ->
            scales.keys.containsAll(cohort.revisions) &&
                ((cohort.files.isEmpty() && cohort.folders.isEmpty()) || openScale != null)
        } && compareCars.all { other ->
            val otherScales = cohortScales.getValue(other.id)
            UNASSIGNED_REVISION in otherScales && other.revisions.all { it.number in otherScales }
        }
        val cohortKey = CohortLoadKey(
            carId = car.id,
            scales = cohortScales,
            members = preview.cohorts.map { c ->
                Triple(c.id, c.revisions to c.otherCarIds, c.folders.map { it.absolutePath } to c.files.map { it.absolutePath })
            },
            repoChangeTick = repoTick
        )
        val hasAnyCohortSources = preview.cohorts.any { it.hasSources() }
        var cancelCohorts = forceCancelCohorts
        var cohortLoadRequest: Pair<Long, CohortLoadRequest>? = null
        var clearCohortTables = false
        var resetCohortProgress = false
        var nextIsLoadingCohorts: Boolean? = null
        if (preview.plotMode == PlotMode.AGGREGATE_SETS && cohortKey != lastCohortLoadKey) {
            lastCohortLoadKey = cohortKey
            val seq = ++cohortLoadSeq
            resetCohortProgress = true
            if (hasAnyCohortSources) {
                nextIsLoadingCohorts = true
                if (cohortScalesReady) {
                    cohortLoadRequest = seq to CohortLoadRequest(car.id, preview.cohorts, compareCars, cohortScales)
                } else {
                    cancelCohorts = true
                    clearCohortTables = true
                }
            } else {
                cancelCohorts = true
                clearCohortTables = true
                nextIsLoadingCohorts = false
            }
        }

        // 3. Recompute derived state & publish ONE atomic snapshot
        val userEditedPulls = userEditedPullSelection
        _uiState.update { prev ->
            var next = mutate(prev)
            if (clearLoadedTables) {
                next = next.copy(loadedTables = emptyList(), tablesById = emptyMap())
            }
            if (nextIsLoadingLogs != null) {
                next = next.copy(isLoadingLogs = nextIsLoadingLogs)
            }
            if (clearCohortTables) {
                next = next.copy(
                    cohortTablesById = emptyMap(),
                    allCohortTables = emptyList(),
                    allCohortTablesById = emptyMap(),
                    cohortLoadProgress = null,
                )
            } else if (resetCohortProgress) {
                next = next.copy(cohortLoadProgress = null)
            }
            if (nextIsLoadingCohorts != null) {
                next = next.copy(isLoadingCohorts = nextIsLoadingCohorts)
            }
            computeDerivedState(next, userEditedPulls)
        }

        // 4. Cancel superseded jobs and register lazy replacements strictly inside stateLock
        if (cancelLogs) {
            logLoadJob?.cancel()
            logLoadJob = null
        }
        val newLogJob = logLoadRequest?.let { (seq, payload) ->
            logLoadJob?.cancel()
            createLogLoadJob(seq, payload).also { logLoadJob = it }
        }

        if (cancelCohorts) {
            cohortLoadJob?.cancel()
            cohortLoadJob = null
        }
        val newCohortJob = cohortLoadRequest?.let { (seq, payload) ->
            cohortLoadJob?.cancel()
            createCohortLoadJob(seq, payload).also { cohortLoadJob = it }
        }

        return JobsToStart(logJob = newLogJob, cohortJob = newCohortJob)
    }

    private fun storedScales(car: Car, revisions: Collection<Int>): Map<Int, Boolean> =
        revisions.associateWith(car::hack5120For) + (UNASSIGNED_REVISION to car.hack5120)

    private fun computeDerivedState(
        base: LogPlotterUiState,
        userEditedPulls: Boolean,
    ): LogPlotterUiState {
        // The run's tables are put back on every pass, so a log load that lands later neither drops nor revives them.
        val real = base.loadedTables.filterNot { it.id.startsWith(PlotterRun.SIDE_PREFIX) }
        val loaded = real + base.runTables.filter { it.id in base.selectedLogIds }.map { PlotterRun.namedAs(it, real) }
        @Suppress("NAME_SHADOWING")
        val base = base.copy(loadedTables = loaded, tablesById = loaded.associateBy { it.id })
        val baseFilter = base.pullFilter.copy(gearFilter = null, goodPullsOnly = false)
        val allDetected = base.loadedTables.flatMap { table ->
            VirtualDynoCalculator.segmentAndAnalyzePulls(table, base.dynoProfile, baseFilter, base.etRanges)
        }
        val filtered = allDetected.filter { p ->
            (base.pullFilter.gearFilter == null || p.gear == base.pullFilter.gearFilter) &&
                (!base.pullFilter.goodPullsOnly || p.quality == PullQuality.GOOD)
        }
        val validPullIds = filtered.map { it.pullId }.toSet()
        val keptPulls = base.selectedPullIds.filter { it in validPullIds }.toSet()
        val nextSelectedPulls = if (keptPulls.isEmpty() && filtered.isNotEmpty() && !userEditedPulls) {
            val best = filtered.sortedWith(
                compareByDescending<PlotterWotPull> { it.quality == PullQuality.GOOD }
                    .thenByDescending { it.revision ?: Int.MIN_VALUE }
                    .thenByDescending { it.rpmEnd - it.rpmStart }
            ).firstOrNull()
            if (best != null) setOf(best.pullId) else emptySet()
        } else keptPulls

        // Both sides, and one real pull to hold them against, once the car's logs are read.
        val runPulls = filtered.filter { it.logId.startsWith(PlotterRun.SIDE_PREFIX) }
        val selectNow = base.selectRunPulls && !base.isLoadingLogs && runPulls.isNotEmpty()
        val selectedPulls = if (!selectNow) nextSelectedPulls else {
            val realPull = if (nextSelectedPulls.any { !it.startsWith(PlotterRun.SIDE_PREFIX) }) null else filtered.filterNot { it.logId.startsWith(PlotterRun.SIDE_PREFIX) }.sortedWith(
                compareByDescending<PlotterWotPull> { it.quality == PullQuality.GOOD }.thenByDescending { it.rpmEnd - it.rpmStart }
            ).firstOrNull()
            nextSelectedPulls + runPulls.map { it.pullId } + listOfNotNull(realPull?.pullId)
        }
        val activePulls = filtered.filter { it.pullId in selectedPulls }

        val cohortResults = base.cohorts.map { cohort ->
            val tables = base.cohortTablesById[cohort.id].orEmpty()
            AggregateSetAnalyzer.aggregateCohort(
                cohortId = cohort.id,
                name = cohort.name,
                colorIndex = cohort.colorIndex,
                tables = tables,
                profile = cohort.profileOverride ?: base.dynoProfile,
                filter = base.pullFilter,
                etRanges = base.etRanges
            )
        }
        val nonEmptyCohorts = cohortResults.filter { it.pullCount > 0 }
        val cohortDeltas = if (nonEmptyCohorts.size < 2) emptyList()
        else {
            val baseCohort = nonEmptyCohorts.first()
            nonEmptyCohorts.drop(1).map { comp ->
                AggregateSetAnalyzer.compareCohorts(baseCohort, comp, base.etRanges)
            }
        }

        val effectiveTables = if (base.plotMode == PlotMode.AGGREGATE_SETS) base.allCohortTables else base.loadedTables
        val catalog = LogChannelCatalog.buildCatalog(
            tables = effectiveTables,
            units = base.units,
            includeDyno = base.plotMode != PlotMode.FULL_LOG
        )
        val catalogById = catalog.associateBy { it.id }

        val nextPanes = adaptPaneConfigs(base, effectiveTables)
        val pk = base.activePicker
        val nextPicker = if (pk != null && pk.first !in nextPanes.indices) null else pk

        return base.copy(
            allDetectedPulls = allDetected,
            filteredPulls = filtered,
            selectedPullIds = selectedPulls,
            activePulls = activePulls,
            selectRunPulls = base.selectRunPulls && !selectNow,
            cohortResults = cohortResults,
            nonEmptyCohortResults = nonEmptyCohorts,
            cohortDeltas = cohortDeltas,
            parameterCatalog = catalog,
            catalogById = catalogById,
            paneConfigs = nextPanes,
            activePicker = nextPicker
        )
    }

    private fun createLogLoadJob(
        seq: Long,
        payload: Triple<List<StoredLog>, List<ExternalLogSource>, Map<Int, Boolean>>,
    ): Job {
        val (stored, external, scales) = payload
        return viewModelScope.launch(start = CoroutineStart.LAZY) {
            val outcome = try {
                val tables = withContext(session.dispatchers.io) {
                    val out = mutableListOf<LogTable>()
                    for (log in stored) {
                        val revNum = log.revision.takeIf { it >= 0 }
                        val label = if (revNum != null) "${revLabel(revNum)} · ${log.name}" else log.name
                        session.plotter.loadLogTable(log.file, log.id, label, revNum, scales.getValue(log.revision), log.carId)?.let { out += it }
                    }
                    for (ext in external) {
                        session.plotter.loadLogTable(ext.file, ext.id, ext.file.name, null, scales.getValue(UNASSIGNED_REVISION))?.let { out += it }
                    }
                    out
                }
                Result.success(tables)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
            synchronized(stateLock) {
                if (seq != logLoadSeq) return@synchronized
                val userEditedPulls = userEditedPullSelection
                outcome.fold(
                    onSuccess = { tables ->
                        val tablesById = tables.associateBy { t -> t.id }
                        _uiState.update { prev ->
                            computeDerivedState(
                                prev.copy(
                                    loadedTables = tables,
                                    tablesById = tablesById,
                                    isLoadingLogs = false
                                ),
                                userEditedPulls
                            )
                        }
                    },
                    onFailure = { err ->
                        lastLogLoadKey = null
                        _uiState.update { prev ->
                            prev.copy(
                                isLoadingLogs = false,
                                statusNotice = "Failed to load logs: ${err.message ?: err::class.simpleName}"
                            )
                        }
                    }
                )
            }
        }
    }

    private data class CohortLoadRequest(
        val carId: String,
        val cohorts: List<LogCohortDefinition>,
        val compareCars: List<Car>,
        val scalesByCar: Map<String, Map<Int, Boolean>>,
    )

    private fun createCohortLoadJob(
        seq: Long,
        payload: CohortLoadRequest,
    ): Job {
        val (carId, cohorts, compareCars, scalesByCar) = payload
        val scales = scalesByCar.getValue(carId)
        return viewModelScope.launch(start = CoroutineStart.LAZY) {
            val outcome = try {
                val loaded = withContext(session.dispatchers.io) {
                    val result = LinkedHashMap<String, List<LogTable>>()
                    val parseCache = HashMap<Triple<String, Boolean, String?>, LogTable?>()

                    fun loadCached(log: CohortLogFile, owner: String?): LogTable? {
                        val path = runCatching { log.file.canonicalPath }.getOrDefault(log.file.absolutePath)
                        val key = Triple(path, log.hack5120, owner)
                        val cached = parseCache.getOrPut(key) {
                            session.plotter.loadLogTable(log.file, log.id, log.label, log.revision, log.hack5120, owner)
                        }
                        return cached?.copy(id = log.id, label = log.label, revision = log.revision)
                    }

                    for (cohort in cohorts) {
                        val memberFiles = LinkedHashMap<String, Pair<CohortLogFile, String?>>()
                        for (rev in cohort.revisions.sorted()) {
                            val revNum = rev.takeIf { it >= 0 }
                            for (log in session.plotter.listRevisionLogs(carId, rev)) {
                                val canon = runCatching { log.file.canonicalPath }.getOrDefault(log.file.absolutePath)
                                val label = if (revNum != null) "${revLabel(revNum)} · ${log.name}" else log.name
                                memberFiles.putIfAbsent(canon, CohortLogFile(log.id, log.file, label, revNum, scales.getValue(rev)) to log.carId)
                            }
                        }
                        for (otherId in cohort.otherCarIds) {
                            val otherCar = compareCars.firstOrNull { it.id == otherId } ?: continue
                            val otherScales = scalesByCar.getValue(otherId)
                            session.plotter.listCarLogs(otherCar).forEach { (rev, logs) ->
                                val revNum = rev.takeIf { it >= 0 }
                                for (log in logs) {
                                    val canon = runCatching { log.file.canonicalPath }.getOrDefault(log.file.absolutePath)
                                    val label = if (revNum != null) "${otherCar.name} ${revLabel(revNum)} · ${log.name}" else "${otherCar.name} · ${log.name}"
                                    memberFiles.putIfAbsent(canon, CohortLogFile("${otherCar.id}/${log.id}", log.file, label, revNum, otherScales.getValue(rev)) to log.carId)
                                }
                            }
                        }
                        for (folder in cohort.folders) {
                            for (f in session.plotter.scanLogFilesInFolder(folder)) {
                                val canon = runCatching { f.canonicalPath }.getOrDefault(f.absolutePath)
                                memberFiles.putIfAbsent(canon, CohortLogFile("folder:$canon", f, "${folder.name}/${f.name}", null, scales.getValue(UNASSIGNED_REVISION)) to null)
                            }
                        }
                        for (f in cohort.files) {
                            val canon = runCatching { f.canonicalPath }.getOrDefault(f.absolutePath)
                            memberFiles.putIfAbsent(canon, CohortLogFile("file:$canon", f, f.name, null, scales.getValue(UNASSIGNED_REVISION)) to null)
                        }

                        val list = memberFiles.values.toList()
                        val tables = mutableListOf<LogTable>()
                        list.forEachIndexed { i, (entry, owner) ->
                            if (list.size > 10 && i % 5 == 0) {
                                synchronized(stateLock) {
                                    if (seq == cohortLoadSeq) {
                                        _uiState.update { prev ->
                                            if (prev.isLoadingCohorts) {
                                                prev.copy(cohortLoadProgress = "Loading ${cohort.name}: ${i + 1}/${list.size} logs…")
                                            } else prev
                                        }
                                    }
                                }
                            }
                            loadCached(entry, owner)?.let { tables += it }
                        }
                        result[cohort.id] = tables
                    }
                    result
                }
                Result.success(loaded)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
            synchronized(stateLock) {
                if (seq != cohortLoadSeq) return@synchronized
                val userEditedPulls = userEditedPullSelection
                outcome.fold(
                    onSuccess = { loaded ->
                        val flattened = loaded.values.flatten()
                        val allCohortTablesById = flattened.associateBy { t -> t.id }
                        _uiState.update { prev ->
                            computeDerivedState(
                                prev.copy(
                                    cohortTablesById = loaded,
                                    allCohortTables = flattened,
                                    allCohortTablesById = allCohortTablesById,
                                    cohortLoadProgress = null,
                                    isLoadingCohorts = false
                                ),
                                userEditedPulls
                            )
                        }
                    },
                    onFailure = { err ->
                        lastCohortLoadKey = null
                        _uiState.update { prev ->
                            prev.copy(
                                cohortLoadProgress = null,
                                isLoadingCohorts = false,
                                statusNotice = "Failed to load set logs: ${err.message ?: err::class.simpleName}"
                            )
                        }
                    }
                )
            }
        }
    }

    private fun LogCohortDefinition.hasSources(): Boolean =
        revisions.isNotEmpty() || otherCarIds.isNotEmpty() || folders.isNotEmpty() || files.isNotEmpty()

    private fun adaptPaneConfigs(
        prev: LogPlotterUiState,
        effectiveTables: List<LogTable>
    ): List<PlotPaneConfig> {
        if (prev.paneConfigs.isEmpty() || !prev.userCustomizedPanes) {
            if (effectiveTables.isEmpty()) return prev.paneConfigs
            val desiredPreset = if (prev.plotMode == PlotMode.FULL_LOG && prev.activeViewPreset == PlotterPreset.DYNO) {
                PlotterPreset.BOOST_SPOOL
            } else {
                prev.activeViewPreset
            }
            return LogChannelCatalog.presetPaneConfigs(
                preset = desiredPreset,
                tables = effectiveTables,
                units = prev.units,
                showCrank = prev.dynoProfile.showCrankEstimate,
                isAggregateSets = prev.plotMode == PlotMode.AGGREGATE_SETS
            )
        }
        val adapted = LogChannelCatalog.adaptPaneIdsForDisplaySettings(
            prev.paneConfigs,
            prev.units,
            prev.dynoProfile.showCrankEstimate
        )
        return if (prev.plotMode == PlotMode.FULL_LOG) {
            val dynoIds = LogChannelCatalog.virtualDynoDescriptors(PlotterUnits.IMPERIAL).map { it.id }.toSet() +
                LogChannelCatalog.virtualDynoDescriptors(PlotterUnits.METRIC).map { it.id }.toSet()
            val stripped = adapted.map { p ->
                p.copy(
                    leftChannelIds = p.leftChannelIds.filterNot { it in dynoIds },
                    rightChannelIds = p.rightChannelIds.filterNot { it in dynoIds }
                )
            }
            if (stripped.all { it.totalSelected == 0 } && effectiveTables.isNotEmpty()) {
                LogChannelCatalog.presetPaneConfigs(
                    PlotterPreset.BOOST_SPOOL,
                    effectiveTables,
                    prev.units,
                    prev.dynoProfile.showCrankEstimate
                )
            } else stripped
        } else adapted
    }

    private fun readRepositorySnapshot(car: Car): Triple<List<Pair<Int, List<StoredLog>>>, List<StoredLog>, List<Car>> {
        val allCustomerCars = session.plotter.allCars()
        val otherCars = allCustomerCars.filter { it.customerId == car.customerId && it.id != car.id }
        val logsByRevision = session.plotter.listCarLogs(car)
            .entries
            .filter { it.value.isNotEmpty() }
            .sortedByDescending { it.key }
            .map { it.key to it.value }
        val allCarLogs = logsByRevision.flatMap { it.second }
        return Triple(logsByRevision, allCarLogs, otherCars)
    }

    private fun computeDefaultLogIds(
        car: Car,
        initialLogId: String?,
        logsByRevision: List<Pair<Int, List<StoredLog>>>,
        allCarLogs: List<StoredLog>
    ): Set<String> = when {
        initialLogId != null && allCarLogs.any { it.id == initialLogId } -> setOf(initialLogId)
        else -> {
            val preferredRev = car.activeRevision
                ?: car.revisions.firstOrNull { it.onTheCar }?.number
            val orderedRevs = buildList {
                if (preferredRev != null) logsByRevision.firstOrNull { it.first == preferredRev }?.let { add(it) }
                logsByRevision.forEach { entry ->
                    if (entry.first != preferredRev) add(entry)
                }
            }
            orderedRevs.take(2).flatMap { it.second }.take(6).map { it.id }.toSet()
        }
    }

    private fun buildDefaultCohorts(availableRevisions: List<Int>): List<LogCohortDefinition> {
        val revsAsc = availableRevisions.sorted()
        val setARevs = if (revsAsc.size >= 2) revsAsc.take(revsAsc.size / 2).toSet() else revsAsc.toSet()
        val setBRevs = if (revsAsc.size >= 2) revsAsc.drop(revsAsc.size / 2).toSet() else emptySet()
        val setALabel = if (setARevs.size == 1) RevisionLogStore.revisionLabel(setARevs.first()) else "Set A"
        val setBLabel = if (setBRevs.size == 1) RevisionLogStore.revisionLabel(setBRevs.first()) else "Set B"
        return listOf(
            LogCohortDefinition("set-a", setALabel, colorIndex = 0, revisions = setARevs),
            LogCohortDefinition("set-b", setBLabel, colorIndex = 1, revisions = setBRevs)
        )
    }

    private fun fmt1(v: Double): String = if (v.isFinite()) String.format(Locale.ROOT, "%.1f", v) else "—"
}
