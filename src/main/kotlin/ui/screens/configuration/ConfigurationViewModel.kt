package ui.screens.configuration

import data.contract.Me7LogFileContract
import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import data.profile.ConfigurationProfile
import data.profile.MapDefinitionRef
import data.project.CarHardware
import data.project.revLabel
import domain.model.me7settings.Me7Settings
import domain.model.med17.PressureSensorInterface
import domain.model.med17.pressureSensorRanges
import domain.model.med17.resolvePressureSensors
import domain.model.me7.Hack5120Mode
import domain.model.optimizer.KfurlSolver
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import domain.port.OptimizerSettings
import domain.port.ProjectWorkspaceState
import domain.session.CarSession
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import ecu.registry.EcuModules
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ui.components.parseDecimalOrNull
import java.io.Closeable
import java.io.File

/** Presentation model for one platform-specific map definition row on Configuration/Setup. */
data class ConfigurationMapRowUi(
    val slotId: String,
    val title: String,
    val isKfzwPrimary: Boolean,
    val isConfigured: Boolean,
    val selectedDefinition: TableDefinition?,
    val selectedName: String,
    val selectedUnit: String,
    val missingReason: String?,
    val recommendedPredicate: ((TableDefinition) -> Boolean)?
)

/**
 * Immutable presentation state for [ConfigurationScreen].
 *
 * Mapped cleanly from [CarSession]'s [domain.port.ProjectWorkspaceRepository] and
 * [domain.port.CalibrationRepository] ports so the Composable never touches global
 * parser, preference, profile, or project singletons directly.
 */
data class ConfigurationUiState(
    val platform: EcuPlatform = EcuPlatform.ME7,
    val hasOpenCar: Boolean = false,
    val openCarId: String? = null,
    /** What is bolted to the open car. */
    val hardware: CarHardware = CarHardware(),
    val hardwareError: String? = null,
    /** The pressure sensor ranges this car can have; null while its file is not read. */
    val pressureRanges: List<Int>? = null,
    val vinText: String = "",
    val showHack5120Card: Boolean = false,
    val hack5120Enabled: Boolean = false,
    /** The BIN [hack5120Enabled] is for, as "Rev. 5", "Rev. 0 (mine.bin)" for the file R0 was copied from, "draft Rev. 6" or a file's name; null when none is open. */
    val hack5120Bin: String? = null,
    val hack5120Hint: String? = null,
    val xdfFile: File = File(""),
    val xdfLoaded: Boolean = false,
    val binFile: File = File(""),
    val binLoaded: Boolean = false,
    val a2lFile: File = File(""),
    val a2lLoaded: Boolean = false,
    val a2lCharCount: Int = 0,
    val kpFile: File = File(""),
    val kpLoaded: Boolean = false,
    val csvFile: File = File(""),
    val csvLoaded: Boolean = false,
    val filesLoaded: Boolean = false,
    val xdfParseError: String? = null,
    val a2lParseError: String? = null,
    val defaultsForPlatform: List<ConfigurationProfile> = emptyList(),
    val usersForPlatform: List<ConfigurationProfile> = emptyList(),
    val profileStatusMessage: String? = null,
    val tableDefinitions: List<TableDefinition> = emptyList(),
    val mapRows: List<ConfigurationMapRowUi> = emptyList(),
    /** The settings pages' constants the definition lacks, each with its page's title. */
    val settingsNotFound: List<Pair<String, String>> = emptyList(),
    val configuredMapCount: Int = 0,
    val missingKfzwSwitchReason: String? = null,
    val kfurlTables: List<TableDefinition> = emptyList(),
    val kfurlSelectedDefinition: TableDefinition? = null,
    val kfurlMissingReason: String? = null,
    val pickerSlotId: String? = null,
    val kfurlPickerOpen: Boolean = false,
    val mapToleranceText: String = "30.0",
    val kfldimxOverheadText: String = "8.0",
    val minThrottleText: String = "80.0",
    val usesAutoDetectedLogs: Boolean = false,
    val logHeadersExpanded: Boolean = false,
    val logHeaders: Map<Me7LogFileContract.Header, String> =
        Me7LogFileContract.Header.entries.associateWith { it.defaultHeader },
    val customizedHeaderCount: Int = 0
) {
    val activePickerRow: ConfigurationMapRowUi?
        get() = pickerSlotId?.let { id -> mapRows.firstOrNull { it.slotId == id } }
}

/**
 * Presentation ViewModel for the Setup / Configuration screen, scoped to [CarSession].
 */
class ConfigurationViewModel(
    private val session: CarSession
) : Closeable {

    private companion object {
        val DEFAULT_HEADER_VALUES: Map<Me7LogFileContract.Header, String> =
            Me7LogFileContract.Header.entries.associateWith { it.defaultHeader }
    }

    private val viewModelScope = CoroutineScope(
        SupervisorJob(session.scope.coroutineContext[Job]) + session.dispatchers.default
    )
    private val stateLock = Any()

    private var activePlatform: EcuPlatform = session.context.family
    private var lastCarId: String? = session.workspace.state.value.openCarId
    private var vinDraft: String = session.workspace.state.value.openCarVin.orEmpty()
    private var lastOptimizerSettings: OptimizerSettings = session.settings.loadOptimizerSettings()
    private var mapToleranceDraft: String = lastOptimizerSettings.mapToleranceMbar.toString()
    private var kfldimxOverheadDraft: String = lastOptimizerSettings.kfldimxOverheadPercent.toString()
    private var minThrottleDraft: String = lastOptimizerSettings.minThrottleAngle.toString()

    private val _uiState = MutableStateFlow(
        ConfigurationUiState(
            platform = activePlatform,
            mapToleranceText = mapToleranceDraft,
            kfldimxOverheadText = kfldimxOverheadDraft,
            minThrottleText = minThrottleDraft,
        )
    )
    val uiState: StateFlow<ConfigurationUiState> = _uiState.asStateFlow()

    init {
        recomputeState()

        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.workspace.state.collect {
                recomputeState()
            }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.calibration.state.collect {
                recomputeState()
            }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.settings.profileVersion.collect {
                recomputeState()
            }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.settings.hardware.collect { hardware ->
                _uiState.update { it.copy(hardware = hardware) }
            }
        }
        if (session.ecuModule.workflow.calibrationGroups.any { CalibrationStepId.PRESSURE_SENSORS in it.steps }) {
            viewModelScope.launch {
                session.calibration.state.collectLatest { cal ->
                    val ranges = if (cal.isReading || cal.isRereadPending || cal.tables.isEmpty()) null
                    else withContext(session.dispatchers.io) { pressureRangesOf(cal) }
                    _uiState.update { it.copy(pressureRanges = ranges) }
                }
            }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.settings.optimizerSettings.collect {
                recomputeState()
            }
        }
    }

    /** A digital sensor's factory range comes from Rev. 0, so those cars' ranges need that file too. */
    private fun pressureRangesOf(cal: CalibrationState): List<Int> {
        val definition = resolvePressureSensors(cal.tables)
        val original = if (definition.interfaceType == PressureSensorInterface.Sent && definition.issue == null) {
            session.context.carId?.let { session.calibration.findRevisionBin(it, 0) }
                ?.let { session.calibration.readTablesFromBin(it, definition.definitions).getOrNull() }
        } else null
        return pressureSensorRanges(cal.tables, original)
    }

    /** Saves a part fitted to the car. Only `car.json` changes; no BIN is touched. */
    fun onHardwareChanged(change: (CarHardware) -> CarHardware) {
        val error = session.settings.saveHardware(change)
        _uiState.update { it.copy(hardwareError = error) }
    }

    fun setPlatform(platform: EcuPlatform) {
        synchronized(stateLock) {
            if (activePlatform == platform) return
            activePlatform = platform
        }
        recomputeState()
    }

    fun lastXdfDirectory(): String = session.workspace.lastXdfDirectory()
    fun lastBinDirectory(): String = session.workspace.lastBinDirectory()
    fun lastKpDirectory(): String = session.workspace.lastKpDirectory()
    fun lastCsvDirectory(): String = session.workspace.lastCsvDirectory()

    fun onXdfSelected(file: File) {
        session.workspace.selectXdfFile(file)
    }

    fun onBinSelected(file: File) {
        session.workspace.selectBinFile(file)
    }

    fun onA2lSelected(file: File) {
        session.workspace.selectA2lFile(file)
    }

    fun onKpSelected(file: File) {
        session.workspace.selectKpFile(file)
    }

    fun onCsvSelected(file: File) {
        session.workspace.selectCsvFile(file)
    }

    fun onClearKp() {
        session.workspace.clearKpFile()
    }

    fun onClearCsv() {
        session.workspace.clearCsvFile()
    }

    fun onMapToleranceChanged(text: String) {
        var toSave: OptimizerSettings? = null
        synchronized(stateLock) {
            mapToleranceDraft = text
            _uiState.update { it.copy(mapToleranceText = text) }
            text.parseDecimalOrNull()?.takeIf { it.isFinite() && it > 0.0 }?.let { v ->
                val updated = session.settings.loadOptimizerSettings().copy(mapToleranceMbar = v)
                lastOptimizerSettings = updated
                toSave = updated
            }
        }
        toSave?.let { session.settings.saveOptimizerSettings(it) }
    }

    fun onKfldimxOverheadChanged(text: String) {
        var toSave: OptimizerSettings? = null
        synchronized(stateLock) {
            kfldimxOverheadDraft = text
            _uiState.update { it.copy(kfldimxOverheadText = text) }
            text.parseDecimalOrNull()?.takeIf { it.isFinite() && it >= 0.0 }?.let { v ->
                val updated = session.settings.loadOptimizerSettings().copy(kfldimxOverheadPercent = v)
                lastOptimizerSettings = updated
                toSave = updated
            }
        }
        toSave?.let { session.settings.saveOptimizerSettings(it) }
    }

    fun onMinThrottleChanged(text: String) {
        var toSave: OptimizerSettings? = null
        synchronized(stateLock) {
            minThrottleDraft = text
            _uiState.update { it.copy(minThrottleText = text) }
            text.parseDecimalOrNull()?.takeIf { it.isFinite() && it in 0.0..100.0 }?.let { v ->
                val updated = session.settings.loadOptimizerSettings().copy(minThrottleAngle = v)
                lastOptimizerSettings = updated
                toSave = updated
            }
        }
        toSave?.let { session.settings.saveOptimizerSettings(it) }
    }

    fun onVinChanged(value: String) {
        synchronized(stateLock) {
            vinDraft = value
            _uiState.update { it.copy(vinText = value) }
        }
        session.workspace.setVin(value)
    }

    fun onHack5120Changed(enabled: Boolean) {
        session.workspace.setHack5120(enabled)
    }

    fun onApplyProfile(profile: ConfigurationProfile) {
        val refusal = session.workspace.applyProfileToCar(profile)
        val message = refusal ?: "Applied profile: ${profile.name}"
        synchronized(stateLock) {
            _uiState.update { it.copy(profileStatusMessage = message) }
        }
    }

    fun onLoadProfileFile(file: File) {
        val message = session.workspace.loadProfileFromFile(file).fold(
            onSuccess = { profile ->
                val refusal = session.workspace.applyProfileToCar(profile)
                if (refusal == null) session.workspace.addUserProfile(profile)
                refusal ?: "Loaded and applied profile: ${profile.name}"
            },
            onFailure = { err ->
                "Failed to load profile: ${err.message}"
            }
        )
        synchronized(stateLock) {
            _uiState.update { it.copy(profileStatusMessage = message) }
        }
    }

    fun onSaveCurrentProfile(name: String, targetFile: File) {
        val message = runCatching {
            val profile = session.workspace.exportCurrentProfile(name)
            session.workspace.saveProfileToFile(profile, targetFile).getOrThrow()
            "Saved profile: $name"
        }.getOrElse { err ->
            "Failed to save profile: ${err.message}"
        }
        synchronized(stateLock) {
            _uiState.update { it.copy(profileStatusMessage = message) }
        }
    }

    fun openMapPicker(slotId: String) {
        synchronized(stateLock) {
            _uiState.update { it.copy(pickerSlotId = slotId) }
        }
    }

    fun dismissMapPicker() {
        synchronized(stateLock) {
            _uiState.update { it.copy(pickerSlotId = null) }
        }
    }

    fun selectMapForActivePicker(definition: TableDefinition) {
        val slotId = synchronized(stateLock) { _uiState.value.pickerSlotId } ?: return
        session.workspace.selectSetupMap(slotId, definition)
        recomputeState()
    }

    fun openKfurlPicker() {
        synchronized(stateLock) {
            _uiState.update { it.copy(kfurlPickerOpen = true) }
        }
    }

    fun dismissKfurlPicker() {
        synchronized(stateLock) {
            _uiState.update { it.copy(kfurlPickerOpen = false) }
        }
    }

    fun selectKfurlMap(definition: TableDefinition) {
        session.calibration.selectMap(CalibrationMapSlot.KFURL, definition)
        recomputeState()
    }

    fun toggleLogHeadersExpanded() {
        synchronized(stateLock) {
            _uiState.update { it.copy(logHeadersExpanded = !it.logHeadersExpanded) }
        }
    }

    fun onLogHeaderChanged(header: Me7LogFileContract.Header, value: String) {
        session.workspace.setLogHeader(header, value)
    }

    override fun close() {
        viewModelScope.cancel()
    }

    /**
     * Rebuilds the screen's state from the workspace and the calibration as they are now. The inputs are read once the
     * lock is held, not by the collector that called: a collector that took its inputs and then waited here would
     * otherwise write older rows over those a newer call had already built, and nothing would correct them.
     */
    private fun recomputeState() {
        synchronized(stateLock) {
            val ws = session.workspace.state.value
            val cal = session.calibration.state.value
            val opt = session.settings.optimizerSettings.value
            val carChanged = ws.openCarId != lastCarId
            if (carChanged) {
                lastCarId = ws.openCarId
                vinDraft = ws.openCarVin.orEmpty()
                lastOptimizerSettings = opt
                mapToleranceDraft = opt.mapToleranceMbar.toString()
                kfldimxOverheadDraft = opt.kfldimxOverheadPercent.toString()
                minThrottleDraft = opt.minThrottleAngle.toString()
            } else if (opt != lastOptimizerSettings) {
                if (opt.mapToleranceMbar != lastOptimizerSettings.mapToleranceMbar) {
                    mapToleranceDraft = opt.mapToleranceMbar.toString()
                }
                if (opt.kfldimxOverheadPercent != lastOptimizerSettings.kfldimxOverheadPercent) {
                    kfldimxOverheadDraft = opt.kfldimxOverheadPercent.toString()
                }
                if (opt.minThrottleAngle != lastOptimizerSettings.minThrottleAngle) {
                    minThrottleDraft = opt.minThrottleAngle.toString()
                }
                lastOptimizerSettings = opt
            }

            val platform = activePlatform
            val platformModule = EcuModules.forPlatform(platform)
            val usesAutoDetectedLogs = platformModule.physics.usesAdaptiveVeModel

            val showHack5120 = ws.openCarFamily?.let {
                EcuModules.forPlatform(it).workflow.capabilities.has5120Hack
            } ?: false
            val hack5120Hint = if (showHack5120) Hack5120Mode.detectHintFromBin(cal.tables) else null

            val openBin = ws.binFile.absoluteFile
            val draft = ws.openDraft
            val hack5120Bin = when {
                !ws.binLoaded -> null
                draft != null && draft.binFile.absoluteFile == openBin -> "draft ${revLabel(draft.number)}"
                else -> {
                    val revision = session.workspace.openBinRevision()
                    val own = ws.revisions.none { it.number == revision && it.file.absoluteFile == openBin }
                    if (revision == null) openBin.name else if (own) "${revLabel(revision)} (${openBin.name})" else revLabel(revision)
                }
            }

            val defs = cal.tableDefinitions
            fun isMissing(ref: MapDefinitionRef): Boolean =
                defs.isNotEmpty() && session.workspace.resolveMapRef(ref, defs) == null

            val missingBySlotId = ws.unresolvedMapRefsBySlotId.filterValues(::isMissing)
            val missingSwitchMaps = ws.unresolvedKfzwSwitchRefs.filter(::isMissing).map { it.tableName }

            // Read-only: the pages take these by name, so there is nothing to select.
            val settingsNotFound = if (cal.definitionsInBin.isEmpty()) emptyList() else {
                platformModule.workflow.settingsPages.flatMap { page ->
                    val found = Me7Settings.resolve(cal.definitionsInBin, page).keys
                    page.names.filterNot(found::contains).map { it to page.title }
                }
            }

            val slots = session.workspace.setupSlots(platform)
            val mapRows = slots.map { slot ->
                val selected = session.workspace.selectedSetupMap(slot.slotId, cal.tables)
                val configured = selected != null
                val missingReason = missingBySlotId[slot.slotId]?.takeUnless { configured }?.let { ref ->
                    "The profile names \"${ref.tableName}\". This definition file has no such table: " +
                        "select the ${slot.title} map yourself."
                }
                ConfigurationMapRowUi(
                    slotId = slot.slotId,
                    title = slot.title,
                    isKfzwPrimary = slot.isKfzwPrimary,
                    isConfigured = configured,
                    selectedDefinition = selected?.first,
                    selectedName = selected?.first?.tableName ?: "Not found",
                    selectedUnit = selected?.first?.zAxis?.unit ?: "-",
                    missingReason = missingReason,
                    recommendedPredicate = slot.recommendedPredicate
                )
            }

            val missingSwitchReason = if (missingSwitchMaps.isNotEmpty()) {
                val heldSwitchMaps = session.calibration.kfzwSwitchMaps()
                    .mapNotNull { it.second?.first?.tableName }
                if (missingSwitchMaps.none { it in heldSwitchMaps }) {
                    "This definition file has no table for these KFZW switch maps the profile names: " +
                        missingSwitchMaps.joinToString { "\"$it\"" } + ". They are not set."
                } else null
            } else null

            val kfurlTables = if (usesAutoDetectedLogs) emptyList()
            else KfurlSolver.kfurlCandidates(cal.tables).map { it.first }
            val selectedKfurl = if (kfurlTables.size > 1) {
                session.calibration.findMap(CalibrationMapSlot.KFURL)?.first
            } else null
            val kfurlMissingReason = if (kfurlTables.size > 1 && selectedKfurl == null) {
                "This definition file holds KFURL ${kfurlTables.size} times: select the table this BIN uses. " +
                    "Until then VE Model and Signal Chain do not offer KFURL, KFPRG or KFPBRK."
            } else null

            val platformName = platform.name
            val defaultsForPlatform = ws.defaultProfiles.filter { it.ecuPlatform == platformName }
            val usersForPlatform = ws.userProfiles.filter { it.ecuPlatform == platformName }

            val customizedHeaders = Me7LogFileContract.Header.entries.count { h ->
                (ws.logHeaders[h] ?: DEFAULT_HEADER_VALUES[h]) != DEFAULT_HEADER_VALUES[h]
            }

            _uiState.update { prev ->
                prev.copy(
                    platform = platform,
                    hasOpenCar = ws.hasOpenCar,
                    openCarId = ws.openCarId,
                    vinText = vinDraft,
                    showHack5120Card = showHack5120,
                    hack5120Enabled = ws.openCarHack5120,
                    hack5120Bin = hack5120Bin,
                    hack5120Hint = hack5120Hint,
                    xdfFile = ws.xdfFile,
                    xdfLoaded = ws.xdfLoaded,
                    binFile = ws.binFile,
                    binLoaded = ws.binLoaded,
                    a2lFile = ws.a2lFile,
                    a2lLoaded = ws.a2lLoaded,
                    a2lCharCount = ws.a2lCharacteristicCount,
                    kpFile = ws.kpFile,
                    kpLoaded = ws.kpLoaded,
                    csvFile = ws.csvFile,
                    csvLoaded = ws.csvLoaded,
                    filesLoaded = ws.filesLoaded,
                    xdfParseError = ws.xdfParseError,
                    a2lParseError = ws.a2lParseError,
                    defaultsForPlatform = defaultsForPlatform,
                    usersForPlatform = usersForPlatform,
                    tableDefinitions = defs,
                    mapRows = mapRows,
                    settingsNotFound = settingsNotFound,
                    configuredMapCount = mapRows.count { it.isConfigured },
                    missingKfzwSwitchReason = missingSwitchReason,
                    kfurlTables = kfurlTables,
                    kfurlSelectedDefinition = selectedKfurl,
                    kfurlMissingReason = kfurlMissingReason,
                    mapToleranceText = mapToleranceDraft,
                    kfldimxOverheadText = kfldimxOverheadDraft,
                    minThrottleText = minThrottleDraft,
                    usesAutoDetectedLogs = usesAutoDetectedLogs,
                    logHeaders = ws.logHeaders,
                    customizedHeaderCount = customizedHeaders
                )
            }
        }
    }
}
