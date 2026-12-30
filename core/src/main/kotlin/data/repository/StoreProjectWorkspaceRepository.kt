package data.repository

import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import data.preferences.PickerIds
import data.preferences.UiPreferencesStore
import data.profile.ConfigurationProfile
import data.profile.MapDefinitionRef
import data.profile.ProfileCatalog
import data.project.Car
import data.project.draft.Draft
import data.project.draft.DraftCar
import data.project.draft.DraftState
import domain.math.map.Map3d
import domain.model.calibration.MapSlotResolver
import domain.port.CalibrationMapSlot
import domain.port.CalibrationRepository
import domain.port.DefaultDispatcherProvider
import domain.port.DispatcherProvider
import domain.port.DraftRepository
import domain.port.ProjectWorkspaceRepository
import domain.port.ProjectWorkspaceState
import domain.port.SetupMapSlotDescriptor
import domain.port.WorkspaceOpenDraft
import domain.port.WorkspaceRevisionBin
import ecu.registry.EcuModules
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import java.io.Closeable
import java.io.File

/**
 * Pure store-backed [ProjectWorkspaceRepository] projecting open-car files, revisions, drafts,
 * profiles, setup map slots, and both ME7 & MED17 log headers directly from [AppProjectController],
 * [CalibrationRepository], [DraftRepository], [ProfileCatalog], and [UiPreferencesStore].
 */
class StoreProjectWorkspaceRepository(
    private val controller: AppProjectController,
    private val calibration: CalibrationRepository,
    private val drafts: DraftRepository,
    private val uiPrefs: UiPreferencesStore,
    private val pinnedCarId: String? = null,
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider,
) : ProjectWorkspaceRepository, Closeable {

    val isCarPinned: Boolean get() = pinnedCarId != null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val refreshLock = Any()
    private val readingPausedDrafts = mutableSetOf<String>()
    private val _state = MutableStateFlow(snapshotNow())
    override val state: StateFlow<ProjectWorkspaceState> = _state.asStateFlow()

    private fun currentCar(): Car? = if (pinnedCarId != null) {
        controller.cars.value.firstOrNull { it.id == pinnedCarId }
    } else {
        controller.openCar.value
    }

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            merge(
                controller.openCar,
                controller.cars,
                controller.defaultProfiles,
                controller.userProfiles,
                controller.profileVersion,
                calibration.state,
                drafts.car,
                drafts.version,
            ).collect {
                refreshNow()
            }
        }
    }

    private fun refreshNow(expectedOpenCarId: String? = null) {
        synchronized(refreshLock) {
            if (expectedOpenCarId != null && controller.openCar.value?.id != expectedOpenCarId) return
            _state.value = snapshotNow(::readPausedDraftScale)
        }
    }

    // Only a cache miss starts a read. Keep one in flight per car until the stamped cache is filled.
    private fun readPausedDraftScale(car: Car, draft: Draft) {
        if (controller.openCar.value?.id != car.id || !readingPausedDrafts.add(car.id)) return
        scope.launch(dispatchers.io) {
            try {
                controller.store.platformOfDraft(car, draft.binFile, draft.definitionId)
            } finally {
                synchronized(refreshLock) { readingPausedDrafts.remove(car.id) }
            }
            refreshNow(expectedOpenCarId = car.id)
        }
    }

    override fun lastXdfDirectory(): String = uiPrefs.lastDirectory(PickerIds.XDF)
    override fun lastBinDirectory(): String = uiPrefs.lastDirectory(PickerIds.BIN)
    override fun lastKpDirectory(): String = uiPrefs.lastDirectory(PickerIds.KP)
    override fun lastCsvDirectory(): String = uiPrefs.lastDirectory(PickerIds.WINOLS_CSV)

    private fun targetCarId(): String? = currentCar()?.id

    override fun selectXdfFile(file: File) {
        val carId = targetCarId() ?: return
        controller.switchDefinitionFileForCar(carId, xdf = file, clearMapsOnNew = true)
        file.parent?.let { uiPrefs.setLastDirectory(PickerIds.XDF, it) }
    }

    override fun selectBinFile(file: File) {
        val carId = targetCarId() ?: return
        controller.setWorkingBinForCar(carId, file)
        file.parent?.let { uiPrefs.setLastDirectory(PickerIds.BIN, it) }
    }

    override fun selectA2lFile(file: File) {
        val carId = targetCarId() ?: return
        controller.switchDefinitionFileForCar(carId, a2l = file, clearMapsOnNew = false)
        file.parent?.let { uiPrefs.setLastDirectory(PickerIds.XDF, it) }
    }

    override fun selectKpFile(file: File) {
        val carId = targetCarId() ?: return
        controller.switchDefinitionFileForCar(carId, kp = file, clearMapsOnNew = true)
        file.parent?.let { uiPrefs.setLastDirectory(PickerIds.KP, it) }
    }

    override fun selectCsvFile(file: File) {
        val carId = targetCarId() ?: return
        controller.switchDefinitionFileForCar(carId, winOlsCsv = file, clearMapsOnNew = false)
        file.parent?.let { uiPrefs.setLastDirectory(PickerIds.WINOLS_CSV, it) }
    }

    override fun clearKpFile() {
        val carId = targetCarId() ?: return
        controller.clearKpFileForCar(carId)
    }

    override fun clearCsvFile() {
        val carId = targetCarId() ?: return
        controller.clearWinOlsCsvFileForCar(carId)
    }

    override fun setVin(vin: String) {
        val carId = targetCarId() ?: return
        controller.setVinForCar(carId, vin)
    }

    override fun setHack5120(enabled: Boolean) {
        val carId = targetCarId() ?: return
        controller.setHack5120ForCar(carId, enabled)
    }

    override fun hack5120Of(log: File): Boolean {
        val car = currentCar() ?: return false
        return controller.store.hack5120Of(car, log) ?: controller.store.platformOfOpenBin(car).hack5120
    }

    override fun openBinRevision(): Int? {
        val car = currentCar() ?: return null
        val bin = car.workingBin?.takeIf { it.isNotEmpty() } ?: return null
        return controller.store.revisionOpenAs(car, File(bin))?.number
    }

    override fun setupSlots(platform: EcuPlatform): List<SetupMapSlotDescriptor> =
        EcuModules.forPlatform(platform).mapCatalog.setupSlots.map { slot ->
            SetupMapSlotDescriptor(
                slotId = slot.slot.storageKey,
                title = slot.title,
                isKfzwPrimary = slot.slot == CalibrationMapSlot.KFZW,
                recommendedPredicate = slot.recommendedPredicate,
            )
        }

    override fun selectedSetupMap(
        slotId: String,
        tables: List<Pair<TableDefinition, Map3d>>,
    ): Pair<TableDefinition, Map3d>? = calibration.findMapByStorageKey(slotId, tables)

    override fun selectSetupMap(slotId: String, definition: TableDefinition) {
        calibration.selectMapByStorageKey(slotId, definition)
    }

    override fun configuredMapCount(tables: List<Pair<TableDefinition, Map3d>>): Int {
        val car = currentCar() ?: return 0
        return car.setup.maps.values.count { assignment -> MapSlotResolver.resolve(assignment, tables) != null }
    }

    override fun resolveMapRef(
        ref: MapDefinitionRef,
        definitions: List<TableDefinition>,
    ): TableDefinition? = ProfileCatalog.resolveMapRef(ref, definitions)

    override fun applyProfileToCar(profile: ConfigurationProfile): String? {
        val carId = targetCarId() ?: return null
        return controller.applyProfileForCar(carId, profile, calibration.state.value.tableDefinitions)
    }

    override fun loadProfileIntoCar(profile: ConfigurationProfile): String? {
        val carId = targetCarId() ?: return null
        return controller.loadProfileForCar(carId, profile, calibration.state.value.tableDefinitions)
    }

    override fun autoApplyProfile(profile: ConfigurationProfile) {
        val carId = targetCarId() ?: return
        controller.autoApplyProfileForCar(carId, profile, calibration.state.value.tableDefinitions)
    }

    override fun loadProfileFromFile(file: File): Result<ConfigurationProfile> =
        controller.loadProfileFromFile(file)

    override fun addUserProfile(profile: ConfigurationProfile) =
        controller.addUserProfile(profile)

    override fun exportCurrentProfile(name: String): ConfigurationProfile {
        val carId = targetCarId() ?: return ConfigurationProfile(name = name)
        return controller.exportCarProfile(carId, name, calibration.state.value.tables)
    }

    override fun saveProfileToFile(profile: ConfigurationProfile, file: File): Result<Unit> =
        controller.saveProfileToFile(profile, file)

    override fun setLogHeader(header: Me7LogFileContract.Header, value: String) {
        val targetCar = currentCar() ?: return
        controller.updateCarSetup(targetCar.id) { setup ->
            val base = setup.settings ?: ConfigurationProfile()
            setup.copy(settings = base.copy(logHeaders = base.logHeaders + (header.name to value)))
        }
        refreshNow()
    }

    override fun setMed17LogHeader(header: Med17LogFileContract.Header, value: String) {
        val targetCar = currentCar() ?: return
        controller.updateCarSetup(targetCar.id) { setup ->
            val base = setup.settings ?: ConfigurationProfile()
            setup.copy(settings = base.copy(med17LogHeaders = base.med17LogHeaders + (header.name to value)))
        }
        refreshNow()
    }

    override fun close() {
        scope.cancel()
    }

    private fun snapshotNow(onPausedDraftScaleMiss: (Car, Draft) -> Unit = { _, _ -> }): ProjectWorkspaceState {
        val car = currentCar()
        val calState = calibration.state.value
        val answer = calState.platformAnswer?.takeIf { it.carId == car?.id }
        val platform = answer?.platform
        val workingBin = car?.workingBin?.let(::File)
        val revisionScales = if (platform == null) emptyMap() else calState.revisionHack5120
        val draftCar = car?.let { DraftCar(it.id, controller.carDir(it.id)) }
        val openDraft = draftCar?.let { (drafts.stateOf(it) as? DraftState.Open)?.draft }
        val revisions = if (car != null) {
            car.revisions.sortedByDescending { it.number }.mapNotNull { rev ->
                val f = controller.revisionBin(car.id, rev.number)
                if (f.isFile) {
                    WorkspaceRevisionBin(
                        number = rev.number,
                        name = rev.name,
                        onTheCar = rev.onTheCar,
                        file = f,
                        hack5120 = car.family == EcuPlatform.ME7 && (revisionScales[rev.number] ?: car.hack5120For(rev.number)),
                        hasOpenDefinition = car.definitionFor(rev.number)?.definitions?.normalized() == car.definitions.normalized(),
                    )
                } else null
            }
        } else emptyList()

        val (unresolvedMaps, unresolvedSwitch) = car?.let { controller.profileCatalog.profileRefsFor(it) }
            ?: (emptyMap<String, MapDefinitionRef>() to emptyList())

        val settings = car?.let(controller::effectiveSettingsFor)
        return ProjectWorkspaceState(
            openCarId = car?.id,
            openCarFamily = car?.family,
            openCarVin = car?.vin,
            openCarHack5120 = car?.family == EcuPlatform.ME7 && (platform?.hack5120 ?: car.hack5120),
            openCarProfileName = car?.profileName,
            xdfFile = car?.definitions?.xdf?.let(::File) ?: File(""),
            binFile = workingBin ?: File(""),
            a2lFile = car?.definitions?.a2l?.let(::File) ?: File(""),
            kpFile = car?.definitions?.kp?.let(::File) ?: File(""),
            csvFile = car?.definitions?.winOlsCsv?.let(::File) ?: File(""),
            xdfParseError = calState.xdfParseError,
            a2lParseError = calState.a2lParseError,
            a2lCharacteristicCount = calState.a2lCharacteristicCount,
            defaultProfiles = controller.defaultProfiles.value,
            userProfiles = controller.userProfiles.value,
            unresolvedMapRefsBySlotId = unresolvedMaps,
            unresolvedKfzwSwitchRefs = unresolvedSwitch,
            revisions = revisions,
            openDraft = openDraft?.let {
                val storedScale = car.draftHack5120 ?: car.hack5120
                val loadedScale = when {
                    car.family != EcuPlatform.ME7 -> false
                    it.binFile.absoluteFile == workingBin?.absoluteFile ->
                        answer?.takeIf { it.binFile == workingBin }?.platform?.hack5120
                    else -> controller.store.cachedDraftHack5120(car, it.binFile, it.definitionId)
                        .also { scale -> if (scale == null) onPausedDraftScaleMiss(car, it) }
                }
                WorkspaceOpenDraft(
                    number = it.number,
                    parent = it.parent,
                    binFile = it.binFile,
                    hack5120 = loadedScale ?: storedScale,
                )
            },
            draftVersion = drafts.version.value,
            logHeaders = Me7LogFileContract.Header.entries.associateWith { h ->
                settings?.logHeaders?.get(h.name) ?: h.defaultHeader
            },
            med17LogHeaders = Med17LogFileContract.Header.entries.associateWith { h ->
                settings?.med17LogHeaders?.get(h.name) ?: h.defaultHeader
            },
        )
    }
}
