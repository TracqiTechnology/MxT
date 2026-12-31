package data.repository

import data.logs.LogDateRange
import data.logs.ImportResult
import data.logs.LogChannelCheck
import data.logs.LogDetector
import data.logs.LogFamilyDetector
import data.logs.LogPolicy
import data.logs.RevisionLogStore
import data.logs.summary
import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import data.profile.ConfigurationProfile
import data.profile.PlsolConfig
import data.profile.PrimaryFuelingConfig
import data.profile.ProfileCatalog
import data.project.Car
import data.project.CarDefinitions
import data.project.CarSetup
import data.project.Customer
import data.project.DefinitionEntry
import data.project.Detection
import data.project.EcuDetector
import data.project.LegacyPreferencesMigration
import data.project.MapAssignment
import data.project.ProjectMigration
import data.project.ProjectStore
import data.project.Revision
import data.project.UnreadableCar
import data.project.draft.Draft
import data.project.draft.DraftCar
import data.project.draft.DraftService
import data.project.draft.ParentLogs
import data.project.draft.StoreBackedDraftProjects
import data.project.revLabel
import data.project.withGasolineDensitiesFrom
import domain.math.map.Map3d
import domain.port.AppProjectRepository
import domain.port.DefaultDispatcherProvider
import domain.port.DispatcherProvider
import domain.port.LogGuess
import domain.port.QuickLogCar
import domain.port.QuickStartRefused
import ecu.api.CalibrationStrategy
import ecu.registry.EcuModules
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.Closeable
import java.io.File
import java.time.LocalDate
import java.util.UUID
import java.util.prefs.Preferences
import kotlin.math.abs

/**
 * Pure store-backed app-level project controller replacing the legacy `CurrentProject`, `PrefsBridge`,
 * `Drafts`, `ProfileManager`, and `ProjectAccess` global singletons.
 *
 * Every mutation persists synchronously to [ProjectStore] (`car.json`) with zero OS preference
 * listeners, zero `EventQueue.invokeLater` capture races, and zero cross-car state bleed.
 */
class AppProjectController(
    val store: ProjectStore,
    val profileCatalog: ProfileCatalog = ProfileCatalog(),
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider,
) : AppProjectRepository, Closeable {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    private val _openCustomer = MutableStateFlow<Customer?>(null)
    override val openCustomer: StateFlow<Customer?> = _openCustomer.asStateFlow()

    private val _openCar = MutableStateFlow<Car?>(null)
    override val openCar: StateFlow<Car?> = _openCar.asStateFlow()

    private val _openEcuFamily = MutableStateFlow<EcuPlatform?>(null)
    override val openEcuFamily: StateFlow<EcuPlatform?> = _openEcuFamily.asStateFlow()

    private val _migrationError = MutableStateFlow<String?>(null)
    override val migrationError: StateFlow<String?> = _migrationError.asStateFlow()

    private val _activeCarId = MutableStateFlow<String?>(null)
    private val _openBinFlow = MutableStateFlow(File(""))
    val openBinFlow: StateFlow<File> = _openBinFlow.asStateFlow()

    private val _profileVersion = MutableStateFlow(0)
    val profileVersion: StateFlow<Int> = _profileVersion.asStateFlow()

    private val _binSelectVersion = MutableStateFlow(0L)
    val binSelectVersion: StateFlow<Long> = _binSelectVersion.asStateFlow()

    val logStore: RevisionLogStore = RevisionLogStore(store, timeNameForCar = { carId ->
        store.cars.value.firstOrNull { it.id == carId }?.let { LogChannelCheck.timeNameFor(it, effectiveSettingsFor(it)) }
    })

    val draftProjects: StoreBackedDraftProjects = StoreBackedDraftProjects(
        store = store,
        activeCarIdFlow = _activeCarId,
        onApplyDefinition = { carId, defId ->
            if (defId != null && _openCar.value?.id == carId) {
                selectActiveDefinition(defId)
            }
        },
    )

    val draftService: DraftService = DraftService(
        initialProjects = draftProjects,
        openBinFlow = _openBinFlow,
        onPointOpenBin = { _, bin -> _openBinFlow.value = bin },
        dispatchers = dispatchers,
    )

    override val customers: StateFlow<List<Customer>> get() = store.customers
    override val cars: StateFlow<List<Car>> get() = store.cars
    override val unreadableCars: StateFlow<List<UnreadableCar>> get() = store.unreadableCars
    override val defaultProfiles: StateFlow<List<ConfigurationProfile>> get() = profileCatalog.defaultProfiles
    override val userProfiles: StateFlow<List<ConfigurationProfile>> get() = profileCatalog.userProfiles

    init {
        store.loadUserProfiles().forEach(profileCatalog::addUserProfile)
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            store.cars.collect { allCars ->
                val open = _openCar.value ?: return@collect
                allCars.firstOrNull { it.id == open.id }?.let { updated ->
                    _openCar.value = updated
                    _openEcuFamily.value = updated.family
                    syncOpenBinFromCar(updated)
                }
            }
        }
    }

    /**
     * Runs one-time v1/v2 `java.util.prefs` migration (read-only via [LegacyPreferencesMigration])
     * into [store], then opens the last active car cleanly.
     */
    fun startup(legacyPrefsRoot: Preferences = LegacyPreferencesMigration.defaultUserRoot()) {
        _openCar.value = null
        _activeCarId.value = null
        _openEcuFamily.value = null
        _openCustomer.value = null
        _openBinFlow.value = File("")
        _migrationError.value = null
        store.cars.value.forEach { draftService.removeUnconfirmedWrite(DraftCar(it.id, store.carDir(it.id))) }

        store.loadUserProfiles().forEach(profileCatalog::addUserProfile)
        val hadCars = store.cars.value.isNotEmpty()
        migrateIfNeeded(legacyPrefsRoot)?.let { _migrationError.value = it }
        if (!hadCars && store.lastCarId == null) {
            store.cars.value.singleOrNull()?.let { store.lastCarId = it.id }
        }
        val last = store.lastCarId?.let { id -> store.cars.value.firstOrNull { it.id == id } }
        if (last != null) {
            openCar(last.id)
        }
    }

    private fun migrateIfNeeded(userRoot: Preferences): String? {
        if (store.migratedFromPreferences) return null
        val snap = LegacyPreferencesMigration.readSnapshot(userRoot = userRoot)
        if (snap == null) {
            store.markMigratedFromPreferences()
            return null
        }
        var customer: Customer? = null
        var car: Car? = null
        return try {
            customer = store.addCustomer(ProjectMigration.CUSTOMER_NAME)
            val bin = snap.workingBin?.let(::File)
            val firstDef = listOfNotNull(
                snap.definitions.xdf,
                snap.definitions.kp,
                snap.definitions.a2l,
                snap.definitions.winOlsCsv,
            ).firstOrNull()?.let(::File)
            val name = (bin ?: firstDef)?.nameWithoutExtension?.ifBlank { null } ?: "My car"
            car = if (bin != null && bin.isFile) {
                store.createCar(
                    customerId = customer.id,
                    name = name,
                    family = snap.family,
                    stockBin = bin,
                    definitions = snap.definitions,
                    profileName = null,
                    partNumber = null,
                    workingBin = bin,
                    r0Name = bin.name,
                    setup = snap.setup,
                )
            } else {
                store.createCarWithoutBin(
                    customerId = customer.id,
                    name = name,
                    family = snap.family,
                    workingBin = snap.workingBin,
                    definitions = snap.definitions,
                    profileName = null,
                    partNumber = null,
                    setup = snap.setup,
                )
            }
            store.markMigratedFromPreferences()
            null
        } catch (e: Exception) {
            car?.let { store.deleteCar(it.id) }
            customer?.let { store.deleteCustomer(it.id) }
            "Could not move your files and settings into MxT's project store: ${e.message}. MxT will try again at the next start."
        }
    }

    override fun addCustomer(name: String, email: String?): Customer = store.addCustomer(name, email)

    override fun openCustomer(id: String) {
        val customer = store.customers.value.firstOrNull { it.id == id } ?: return
        val open = _openCar.value
        if (open != null && open.customerId != id) closeCar()
        _openCustomer.value = customer
        store.lastCustomerId = id
    }

    override fun closeCustomer() {
        closeCar()
        _openCustomer.value = null
    }

    override fun createCar(
        customerId: String,
        name: String,
        family: EcuPlatform,
        stockBin: File,
        definitions: CarDefinitions,
        profileName: String?,
        partNumber: String?,
        workingBin: File,
        r0Name: String,
        setup: CarSetup,
        profileSource: String?,
    ): Car = store.createCar(
        customerId = customerId,
        name = name,
        family = family,
        stockBin = stockBin,
        definitions = definitions,
        profileName = profileName,
        partNumber = partNumber,
        workingBin = workingBin,
        r0Name = r0Name,
        setup = setup,
        profileSource = profileSource,
    )

    override fun createCarWithoutBin(
        customerId: String,
        name: String,
        family: EcuPlatform,
        workingBin: String?,
        definitions: CarDefinitions,
        profileName: String?,
        partNumber: String?,
        setup: CarSetup,
        profileSource: String?,
    ): Car = store.createCarWithoutBin(
        customerId = customerId,
        name = name,
        family = family,
        workingBin = workingBin,
        definitions = definitions,
        profileName = profileName,
        partNumber = partNumber,
        setup = setup,
        profileSource = profileSource,
    )

    override fun openCar(id: String) {
        val saved = store.cars.value.firstOrNull { it.id == id } ?: throw NoSuchElementException("No car $id")
        val draftCar = DraftCar(id, store.carDir(id))
        val draftDefinition = saved.workingBin?.let(::File)?.takeIf(draftCar::isDraftBin)
            ?.let { draftService.draftOf(draftCar)?.definitionId }
        val draftEntry = saved.effectiveLibrary().firstOrNull { it.id == draftDefinition }
        val loaded = if (draftEntry != null && draftEntry.definitions.normalized() != saved.definitions.normalized()) {
            store.updateCar(id) { it.using(draftEntry) }
        } else saved
        val car = if (reconcileDisplacement(loaded) != loaded.setup.settings) {
            store.updateCar(loaded.id) { current ->
                current.copy(setup = current.setup.copy(settings = reconcileDisplacement(current)))
            }
        } else {
            loaded
        }
        if (car.customerId == ProjectStore.UNFILED_CUSTOMER_ID) store.ensureUnfiledCustomer()
        _openCustomer.value = store.customers.value.firstOrNull { it.id == car.customerId }
        val left = _openCar.value?.id?.takeIf { it != car.id }
        _openCar.value = car
        _activeCarId.value = car.id
        _openEcuFamily.value = car.family
        syncOpenBinFromCar(car)
        left?.let { draftService.removeUnconfirmedWrite(DraftCar(it, store.carDir(it))) }
        store.lastCustomerId = car.customerId
        store.lastCarId = car.id
    }

    private fun reconcileDisplacement(car: Car): ConfigurationProfile? {
        val settings = car.setup.settings ?: return null
        val primary = settings.primaryFueling
        val total = ProfileCatalog.totalDisplacement(primary.displacement, primary.numCylinders)
        val normalized = settings.copy(primaryFueling = primary.copy(displacement = total))
        // MED17 engine inputs belong to the injection setup, including cars where they have yet to be entered.
        if (car.family == EcuPlatform.MED17) return normalized
        val bundled = defaultProfiles.value.firstOrNull { it.name == car.profileName }
        val defaultPrimary = bundled?.primaryFueling ?: PrimaryFuelingConfig()
        val defaultTotal = ProfileCatalog.totalDisplacement(defaultPrimary.displacement, defaultPrimary.numCylinders)
        val defaultPlsol = bundled?.plsol?.displacement ?: PlsolConfig().displacement
        val plsol = settings.plsol.displacement
        // A stored per-cylinder value is explicit even when it normalizes to today's default total.
        val primaryChanged = total != primary.displacement || abs(total - defaultTotal) >= 1e-6
        val plsolChanged = abs(plsol - defaultPlsol) >= 1e-6
        if (!primaryChanged && !plsolChanged) return normalized
        val retained = if (!primaryChanged && plsol.isFinite() && plsol > 0.0) plsol else total
        return normalized.copy(
            primaryFueling = primary.copy(displacement = retained),
            plsol = settings.plsol.copy(displacement = retained),
        )
    }

    override fun closeCar() {
        val left = _openCar.value?.id ?: return
        _openCar.value = null
        _activeCarId.value = null
        _openEcuFamily.value = null
        _openBinFlow.value = File("")
        draftService.removeUnconfirmedWrite(DraftCar(left, store.carDir(left)))
        store.lastCarId = null
    }

    override fun openRevision(revisionNumber: Int) {
        val openId = _openCar.value?.id ?: return
        val revBin = store.revisionBin(openId, revisionNumber)
        val updated = store.updateCar(openId) { c ->
            require(c.revisions.any { it.number == revisionNumber }) { "No revision $revisionNumber" }
            val entry = c.definitionFor(revisionNumber)
            val nextDefs = entry?.definitions ?: c.definitions
            val defsChanged = entry != null && nextDefs.normalized() != c.definitions.normalized()
            val nextSetup = if (defsChanged) {
                c.setup.copy(maps = entry!!.maps, kfzwSwitchMaps = entry.kfzwSwitchMaps)
            } else {
                c.setup
            }
            c.copy(
                activeRevision = revisionNumber,
                workingBin = revBin.absolutePath,
                definitions = nextDefs,
                setup = nextSetup,
            )
        }
        if (_openCar.value?.id == openId) {
            _openCar.value = updated
            syncOpenBinFromCar(updated)
        }
    }

    override fun markRevisionOnTheCar(revisionNumber: Int) {
        val open = _openCar.value ?: return
        store.setOnTheCar(open.id, revisionNumber)
        val hasOpenDraft = draftService.draftOf(DraftCar(open.id, store.carDir(open.id))) != null
        if (!hasOpenDraft) {
            openRevision(revisionNumber)
        }
    }

    override fun importRevision(
        carId: String,
        bin: File,
        name: String,
        flashedOn: LocalDate?,
        onTheCar: Boolean,
        parent: Int?,
        definitionId: String?,
    ): Revision {
        val hadNoBin = store.cars.value.firstOrNull { it.id == carId }?.let {
            it.revisions.isEmpty() || it.workingBin.isNullOrEmpty()
        } ?: false
        val created = store.importRevision(
            carId = carId,
            bin = bin,
            name = name,
            flashedOn = flashedOn,
            onTheCar = onTheCar,
            parent = parent,
            definitionId = definitionId,
        )
        if (hadNoBin && _openCar.value?.id == carId) {
            openRevision(created.number)
        }
        return created
    }

    override fun addDefinition(carId: String, definitions: CarDefinitions): DefinitionEntry =
        store.addDefinition(carId, definitions)

    override fun selectRevisionDefinition(revisionNumber: Int, definitionId: String) {
        val open = _openCar.value ?: return
        store.setRevisionDefinition(open.id, revisionNumber, definitionId)
        val current = store.cars.value.firstOrNull { it.id == open.id } ?: return
        val isViewingDraft = draftService.draftOf(DraftCar(current.id, store.carDir(current.id)))?.let { draft ->
            val wb = current.workingBin?.takeIf { it.isNotEmpty() }
            wb != null && runCatching { File(wb).canonicalFile == draft.binFile.canonicalFile }.getOrDefault(false)
        } ?: false
        val isViewingRevision = isWorkingBinForRevision(current, revisionNumber) ||
            (!isViewingDraft && (current.activeRevision == revisionNumber ||
                (current.activeRevision == null && current.resolvedActiveRevision()?.number == revisionNumber)))
        if (isViewingRevision) {
            val entry = current.definitionFor(revisionNumber) ?: return
            applyDefinitionEntry(current.id, entry)
        }
    }

    override fun selectActiveDefinition(definitionId: String) {
        val open = _openCar.value ?: return
        val current = store.cars.value.firstOrNull { it.id == open.id } ?: return
        val entry = current.effectiveLibrary().firstOrNull { it.id == definitionId } ?: return
        applyDefinitionEntry(current.id, entry)
    }

    override fun useDefinition(definitionId: String) {
        val open = _openCar.value ?: return
        chooseDefinition(open.id) { car ->
            car.using(
                requireNotNull(car.effectiveLibrary().firstOrNull { it.id == definitionId }) {
                    "It is no longer on this car"
                }
            )
        }
    }

    override fun switchDefinitionFile(
        xdf: File?,
        kp: File?,
        a2l: File?,
        winOlsCsv: File?,
        clearMapsOnNew: Boolean,
    ) {
        val openId = _openCar.value?.id ?: return
        switchDefinitionFileForCar(openId, xdf, kp, a2l, winOlsCsv, clearMapsOnNew)
    }

    fun switchDefinitionFileForCar(
        carId: String,
        xdf: File? = null,
        kp: File? = null,
        a2l: File? = null,
        winOlsCsv: File? = null,
        clearMapsOnNew: Boolean = false,
    ) = chooseDefinition(carId) { c ->
        val candidateDefs = c.definitions.copy(
            xdf = xdf?.absolutePath ?: c.definitions.xdf,
            kp = kp?.absolutePath ?: c.definitions.kp,
            a2l = a2l?.absolutePath ?: c.definitions.a2l,
            winOlsCsv = winOlsCsv?.absolutePath ?: c.definitions.winOlsCsv,
        ).normalized()
        val existing = c.effectiveLibrary().firstOrNull { it.definitions.normalized() == candidateDefs }
        when {
            existing != null -> c.using(existing)
            clearMapsOnNew -> c.copy(
                definitions = candidateDefs,
                setup = c.setup.copy(maps = emptyMap(), kfzwSwitchMaps = emptyList()),
            )
            else -> c.copy(definitions = candidateDefs)
        }
    }

    override fun clearKpFile() {
        val openId = _openCar.value?.id ?: return
        clearKpFileForCar(openId)
    }

    fun clearKpFileForCar(carId: String) {
        // With no file to clear there is no choice to record (the File menu offers this at any time).
        if (store.cars.value.firstOrNull { it.id == carId }?.definitions?.kp == null) return
        chooseDefinition(carId) { c -> c.without(c.definitions.copy(kp = null).normalized()) }
    }

    override fun clearWinOlsCsvFile() {
        val openId = _openCar.value?.id ?: return
        clearWinOlsCsvFileForCar(openId)
    }

    fun clearWinOlsCsvFileForCar(carId: String) {
        if (store.cars.value.firstOrNull { it.id == carId }?.definitions?.winOlsCsv == null) return
        chooseDefinition(carId) { c -> c.without(c.definitions.copy(winOlsCsv = null).normalized()) }
    }

    /** [this] with [remaining] in use after a file was cleared: the library's entry for it, if it has one. */
    private fun Car.without(remaining: CarDefinitions): Car =
        effectiveLibrary().firstOrNull { it.definitions.normalized() == remaining }?.let { using(it) }
            ?: copy(definitions = remaining)

    /** [this] with [entry]'s files and map assignments in use. */
    private fun Car.using(entry: DefinitionEntry): Car =
        if (entry.definitions.normalized() == definitions.normalized()) this
        else copy(
            definitions = entry.definitions,
            setup = setup.copy(maps = entry.maps, kfzwSwitchMaps = entry.kfzwSwitchMaps),
        )

    /**
     * Puts the definition [choose] picks in use on [carId] and records it on what is open: the draft in its
     * draft.json, or the open revision, in one update with the activation. No other revision or draft changes.
     * Throws, leaving the car as it was, when the choice cannot be recorded.
     */
    private fun chooseDefinition(carId: String, choose: (Car) -> Car) {
        val draftCar = DraftCar(carId, store.carDir(carId))
        var replaced: Draft? = null
        val updated = try {
            store.updateCar(carId) { c ->
                val next = choose(c).withEntryForDefinitionInUse(before = c)
                val inUse = next.definitions.normalized()
                val id = next.effectiveLibrary().firstOrNull { it.definitions.normalized() == inUse }?.id
                val bin = c.workingBin?.takeIf { it.isNotEmpty() }?.let(::File)
                if (id == null || bin == null) return@updateCar next
                val draft = draftService.draftOf(draftCar)?.takeIf { sameFile(it.binFile, bin) }
                if (draft != null) {
                    check(draftService.recordDefinition(draftCar, id)) { "The draft is no longer open" }
                    replaced = draft
                    next
                } else {
                    val open = store.revisionOpenAs(c, bin)?.number
                    next.copy(revisions = next.revisions.map { if (it.number == open) it.copy(definitionId = id) else it })
                }
            }
        } catch (e: Exception) {
            replaced?.let { runCatching { draftService.recordDefinition(draftCar, it.definitionId) } }
            throw e
        }
        if (replaced != null) draftService.refresh()
        if (_openCar.value?.id == carId) {
            _openCar.value = updated
        }
    }

    /**
     * [this], changed from [before], with a library entry for the definition in use (a new file, or a cleared one, can
     * leave one that no entry has). A car from before the library first gets its previous definition as an entry,
     * under the id its revisions and draft already name, so they keep it.
     */
    private fun Car.withEntryForDefinitionInUse(before: Car): Car {
        val inUse = definitions.normalized()
        if (!inUse.hasDefinitionSource) return this
        if (definitionLibrary.isEmpty() && inUse == before.definitions.normalized()) return this
        val known = definitionLibrary.ifEmpty { before.effectiveLibrary() }
        val library = if (known.any { it.definitions.normalized() == inUse }) known else known + DefinitionEntry(
            id = UUID.randomUUID().toString(),
            name = inUse.primaryFileName ?: "Definition",
            definitions = inUse,
            maps = setup.maps,
            kfzwSwitchMaps = setup.kfzwSwitchMaps,
        )
        val unnamed = known.firstOrNull()?.id?.takeIf { definitionLibrary.isEmpty() }
        return copy(
            definitionLibrary = library,
            revisions = if (unnamed == null) revisions
            else revisions.map { if (it.definitionId == null) it.copy(definitionId = unnamed) else it },
        )
    }

    override fun setWorkingBin(file: File) {
        val openId = _openCar.value?.id ?: return
        setWorkingBinForCar(openId, file)
    }

    fun setWorkingBinForCar(carId: String, file: File) {
        val updated = store.updateCar(carId) { it.copy(workingBin = file.absolutePath) }
        if (_openCar.value?.id == carId) {
            _openCar.value = updated
            syncOpenBinFromCar(updated)
            _binSelectVersion.update { it + 1 }
        }
    }

    override fun setCarName(name: String) {
        val open = _openCar.value ?: return
        if (name.isBlank()) return
        store.setCarName(open.id, name)
    }

    override fun setVin(raw: String?) {
        val open = _openCar.value ?: return
        setVinForCar(open.id, raw)
    }

    fun setVinForCar(carId: String, raw: String?) {
        store.setVin(carId, raw)
    }

    override fun setHack5120(enabled: Boolean) {
        val open = _openCar.value ?: return
        setHack5120ForCar(open.id, enabled)
    }

    fun setHack5120ForCar(carId: String, enabled: Boolean) {
        store.setHack5120(carId, enabled)
    }

    override fun setProfileName(name: String?) {
        val open = _openCar.value ?: return
        store.updateCar(open.id) { it.copy(profileName = name, profileSource = null) }
    }

    override fun loadProfileForOpenCar(
        profile: ConfigurationProfile,
        tableDefinitions: List<TableDefinition>,
    ): String? {
        val open = _openCar.value ?: return null
        return loadProfileForCar(open.id, profile, tableDefinitions)
    }

    /**
     * Saves [profile] to `<root>/profiles/` and applies it to [carId] atomically: both succeed or neither changes.
     * Returns a refusal message without writing when the profile targets another ECU family.
     */
    fun loadProfileForCar(
        carId: String,
        profile: ConfigurationProfile,
        tableDefinitions: List<TableDefinition>,
    ): String? {
        val car = store.cars.value.firstOrNull { it.id == carId } ?: return null
        val profileFamily = EcuPlatform.entries.firstOrNull { it.name == profile.ecuPlatform }
        if (profileFamily != null && profileFamily != car.family) {
            return "This profile is for ${profileFamily.shortName}; this car is ${car.family.shortName}"
        }
        val updated = store.saveUserProfileAndUpdateCar(profile, car.id) { current ->
            applyProfileTransform(current, profile, tableDefinitions, recordProfileName = true)
        }
        if (_openCar.value?.id == carId) {
            _openCar.value = updated
        }
        profileCatalog.addUserProfile(profile)
        _profileVersion.update { it + 1 }
        return null
    }

    override fun applyProfile(
        profile: ConfigurationProfile,
        tableDefinitions: List<TableDefinition>,
    ): String? {
        val open = _openCar.value ?: return null
        return applyProfileForCar(open.id, profile, tableDefinitions)
    }

    fun applyProfileForCar(
        carId: String,
        profile: ConfigurationProfile,
        tableDefinitions: List<TableDefinition>,
    ): String? {
        val car = store.cars.value.firstOrNull { it.id == carId } ?: return null
        val profileFamily = EcuPlatform.entries.firstOrNull { it.name == profile.ecuPlatform }
        if (profileFamily != null && profileFamily != car.family) {
            return "This profile is for ${profileFamily.shortName}; this car is ${car.family.shortName}"
        }
        applyProfileToCar(car.id, profile, tableDefinitions, recordProfileName = true)
        return null
    }

    fun autoApplyProfile(profile: ConfigurationProfile, tableDefinitions: List<TableDefinition>) {
        val open = _openCar.value ?: return
        autoApplyProfileForCar(open.id, profile, tableDefinitions)
    }

    fun autoApplyProfileForCar(carId: String, profile: ConfigurationProfile, tableDefinitions: List<TableDefinition>) {
        if (store.cars.value.none { it.id == carId }) return
        applyProfileToCar(carId, profile, tableDefinitions, recordProfileName = false)
    }

    /** Atomically updates the open car's [CarSetup] (and matching definition library entry) in [ProjectStore]. */
    fun updateOpenCarSetup(transform: (CarSetup) -> CarSetup): Car? {
        val openId = _openCar.value?.id ?: return null
        return updateCarSetup(openId, transform)
    }

    fun updateCarSetup(carId: String, transform: (CarSetup) -> CarSetup): Car =
        store.updateCar(carId) { current ->
            val initial = transform(current.setup)
            val nextSetup = if (current.setup.settings == null && initial.settings != null) {
                val recorded = recordedProfileFor(current)
                if (recorded != null) transform(bringInitialSettings(current.family, current.setup, recorded))
                else initial
            } else {
                initial
            }
            val normDefs = current.definitions.normalized()
            val updatedLib = if (normDefs.hasDefinitionSource && current.definitionLibrary.isNotEmpty()) {
                current.definitionLibrary.map { entry ->
                    if (entry.definitions.normalized() == normDefs) {
                        entry.copy(maps = nextSetup.maps, kfzwSwitchMaps = nextSetup.kfzwSwitchMaps)
                    } else entry
                }
            } else current.definitionLibrary
            current.copy(setup = nextSetup, definitionLibrary = updatedLib)
        }

    /**
     * The settings in force for [car]: its saved [CarSetup.settings] when present, else the settings of its
     * recorded profile when one is recorded and found, else null (app defaults).
     */
    internal fun effectiveSettingsFor(car: Car): ConfigurationProfile? =
        ProfileCatalog.effectiveSettingsFor(car, defaultProfiles.value, userProfiles.value)

    private fun recordedProfileFor(car: Car): ConfigurationProfile? {
        val name = car.profileName
        if (name == null || name == Car.NO_PROFILE) return null
        return car.profileFrom(profileCatalog.defaultProfiles.value, profileCatalog.userProfiles.value)
    }

    private fun bringInitialSettings(
        family: EcuPlatform,
        setup: CarSetup,
        profile: ConfigurationProfile,
    ): CarSetup {
        val normalizedSettings = ProfileCatalog.normalizeSettingsFromProfile(profile, existing = null)
        val nothingSaved = family == EcuPlatform.MED17
        val nextHardware = setup.hardware.copy(
            displacementUnset = (nothingSaved || setup.hardware.displacementUnset) && !profile.bringsDisplacement,
            cylindersUnset = (nothingSaved || setup.hardware.cylindersUnset) && !profile.bringsCylinders,
        )
        return setup.copy(settings = normalizedSettings, hardware = nextHardware)
    }

    override fun addUserProfile(profile: ConfigurationProfile) {
        store.saveUserProfile(profile)
        profileCatalog.addUserProfile(profile)
    }

    override fun loadProfileFromFile(file: File): Result<ConfigurationProfile> =
        runCatching { ProfileCatalog.loadFromFile(file) }

    override fun saveProfileToFile(profile: ConfigurationProfile, file: File): Result<Unit> =
        runCatching { ProfileCatalog.saveToFile(profile, file) }

    override fun exportOpenCarProfile(
        name: String,
        tables: List<Pair<TableDefinition, Map3d>>,
    ): ConfigurationProfile {
        val open = _openCar.value
            ?: return ConfigurationProfile(name = name)
        return ProfileCatalog.exportCarProfile(open, name, tables)
    }

    fun exportCarProfile(
        carId: String,
        name: String,
        tables: List<Pair<TableDefinition, Map3d>>,
    ): ConfigurationProfile {
        val car = store.cars.value.firstOrNull { it.id == carId }
            ?: return ConfigurationProfile(name = name)
        return ProfileCatalog.exportCarProfile(car, name, tables)
    }

    override fun setCalibrationStrategy(carId: String, strategy: CalibrationStrategy) {
        val car = openCar.value?.takeIf { it.id == carId } ?: return
        if (EcuModules.forPlatform(car.family).calibrationStrategies == null) return
        updateCarSetup(carId) { it.copy(calibrationStrategy = strategy) }
    }

    override fun detectEcuForBin(bin: File): Detection =
        EcuDetector.detect(bin, profileCatalog.allProfiles)

    override fun openUnfiled() {
        store.ensureUnfiledCustomer()
        openCustomer(ProjectStore.UNFILED_CUSTOMER_ID)
    }

    override fun startCarFromBin(
        bin: File,
        name: String,
        family: EcuPlatform,
        definitions: CarDefinitions,
        profileName: String?,
        partNumber: String?,
        setup: CarSetup,
        profileSource: String?,
    ): Car {
        val unfiled = store.ensureUnfiledCustomer()
        val car = try {
            // The car's working BIN is its own R0 from the start: the user's file is only ever read.
            store.createCar(
                customerId = unfiled.id, name = name, family = family, stockBin = bin,
                definitions = definitions, profileName = profileName, partNumber = partNumber,
                workingBin = bin, workingBinIsR0 = true, setup = setup, copyNoticePending = true, profileSource = profileSource,
            )
        } catch (e: Exception) {
            throw QuickStartRefused("Could not copy ${bin.name} into a new car: ${e.message ?: e.javaClass.simpleName}")
        }
        try {
            draftService.create(DraftCar(car.id, store.carDir(car.id)))
        } catch (e: Exception) {
            removeCarCompletely(car.id)
            throw QuickStartRefused("Could not start Rev. 1 for ${bin.name}: ${(e as? data.project.draft.DraftRefused)?.reason ?: e.message ?: e.javaClass.simpleName}")
        }
        return store.cars.value.firstOrNull { it.id == car.id } ?: car
    }

    override fun inspectLog(log: File): LogGuess {
        val facts = LogDetector.inspect(log)
        if (LogPolicy.unusableText(log.name, facts) != null) return LogGuess(facts, emptyList())
        return LogGuess(facts, LogFamilyDetector.candidates(facts, profileCatalog.allProfiles))
    }

    override fun startCarFromLog(log: File, name: String, family: EcuPlatform): QuickLogCar {
        val facts = LogDetector.inspect(log)
        LogPolicy.unusableText(log.name, facts)?.let { throw QuickStartRefused(it) }
        val unfiled = store.ensureUnfiledCustomer()
        val car = try {
            store.createCarWithoutBin(
                customerId = unfiled.id, name = name, family = family, workingBin = null,
                definitions = CarDefinitions(), profileName = Car.NO_PROFILE, partNumber = null,
            )
        } catch (e: Exception) {
            throw QuickStartRefused("Could not create a car for ${log.name}: ${e.message ?: e.javaClass.simpleName}")
        }
        val stored = when (val result = logStore.importOne(car, RevisionLogStore.UNASSIGNED_REVISION, log)) {
            is ImportResult.Imported -> result.log
            else -> {
                removeCarCompletely(car.id)
                throw QuickStartRefused(result.summary(RevisionLogStore.UNASSIGNED_REVISION))
            }
        }
        return QuickLogCar(car, stored.id)
    }

    override fun fileCarUnderCustomer(carId: String, customerId: String) {
        store.moveCar(carId, customerId)
        if (_openCar.value?.id == carId) {
            _openCustomer.value = store.customers.value.firstOrNull { it.id == customerId }
            store.lastCustomerId = customerId
        }
    }

    override fun deleteCar(carId: String) {
        if (_openCar.value?.id == carId) closeCar()
        removeCarCompletely(carId)
    }

    override fun setLogRange(carId: String, range: LogDateRange?) {
        store.updateCar(carId) { it.copy(logRange = range) }
    }

    override fun dismissCopyNotice(carId: String) {
        store.updateCar(carId) { it.copy(copyNoticePending = false) }
    }

    override fun exportRevisionBin(carId: String, revision: Int, target: File): File {
        val car = store.cars.value.firstOrNull { it.id == carId } ?: throw QuickStartRefused("No such car")
        val draft = draftService.draftOf(DraftCar(carId, store.carDir(carId)))
        val source = when {
            draft != null && draft.number == revision -> draft.binFile
            car.revisions.any { it.number == revision } -> store.revisionBin(carId, revision)
            else -> throw QuickStartRefused("${car.name} has no ${revLabel(revision)}")
        }
        if (!source.isFile) throw QuickStartRefused("${revLabel(revision)}'s BIN is missing: ${source.name}")
        val canonicalTarget = runCatching { target.absoluteFile.canonicalFile }.getOrDefault(target.absoluteFile)
        val canonicalRoot = runCatching { store.root.absoluteFile.canonicalFile }.getOrDefault(store.root.absoluteFile)
        if (canonicalTarget.path.startsWith(canonicalRoot.path + File.separator)) {
            throw QuickStartRefused("Choose a folder outside MxT's project folder: exporting there could replace a revision.")
        }
        if (canonicalTarget == runCatching { source.canonicalFile }.getOrDefault(source)) {
            throw QuickStartRefused("That is the file being exported.")
        }
        // The user's own BIN, from which a revision was made, is never replaced: not by a path that names it,
        // and not by a link or a second name for it.
        // That holds for every car in the store, not only this one: a second quick car's original is as much
        // the user's file as this car's.
        val original = store.cars.value.asSequence().flatMap { it.revisions.asSequence() }.firstNotNullOfOrNull { rev ->
            rev.sourcePath?.let(::File)?.takeIf { sameFile(it, target) }
        }
        if (original != null) {
            throw QuickStartRefused("That is ${original.name}, a file a car here was made from. MxT never writes to your own files: pick another name or folder.")
        }
        try {
            ProjectStore.copyVerified(source, target)
        } catch (e: Exception) {
            throw QuickStartRefused("Could not export ${revLabel(revision)}: ${e.message ?: e.javaClass.simpleName}")
        }
        return target
    }

    /** True when [a] and [b] are the same file: one path, a link to it or a second name for it. */
    private fun sameFile(a: File, b: File): Boolean {
        if (a.absoluteFile.normalize() == b.absoluteFile.normalize()) return true
        val ca = runCatching { a.canonicalFile }.getOrNull()
        val cb = runCatching { b.canonicalFile }.getOrNull()
        if (ca != null && ca == cb) return true
        return runCatching { b.exists() && a.exists() && java.nio.file.Files.isSameFile(a.toPath(), b.toPath()) }.getOrDefault(false)
    }

    /**
     * Removes the car's folder with its draft in one checked move. Nothing is touched beforehand: when the
     * folder cannot be moved this throws with the car, its draft and its edits exactly as they were, and a car
     * that is still on disk is never reported as deleted. The folder holds the draft, so no separate draft
     * discard is needed (and one run first would delete the user's edits before the move could fail).
     */
    private fun removeCarCompletely(carId: String) {
        store.deleteCar(carId, includeDraft = true)
    }

    override fun revisionBin(carId: String, revisionNumber: Int): File =
        store.revisionBin(carId, revisionNumber)

    override fun carDir(carId: String): File = store.carDir(carId)

    override fun resetActiveWorkspace() {
        val openId = _openCar.value?.id ?: return
        val updated = store.updateCar(openId) { c ->
            c.copy(
                workingBin = null,
                definitions = CarDefinitions(),
                setup = c.setup.copy(
                    maps = emptyMap(),
                    kfzwSwitchMaps = emptyList(),
                    settings = c.setup.settings?.copy(logHeaders = emptyMap()),
                ),
                definitionLibrary = emptyList(),
            )
        }
        if (_openCar.value?.id == openId) {
            _openCar.value = updated
            syncOpenBinFromCar(updated)
        }
    }

    private fun applyProfileToCar(
        carId: String,
        profile: ConfigurationProfile,
        tableDefinitions: List<TableDefinition>,
        recordProfileName: Boolean,
    ) {
        val updated = store.updateCar(carId) { current ->
            applyProfileTransform(current, profile, tableDefinitions, recordProfileName)
        }
        if (_openCar.value?.id == carId) {
            _openCar.value = updated
        }
        _profileVersion.update { it + 1 }
    }

    private fun applyProfileTransform(
        current: Car,
        profile: ConfigurationProfile,
        tableDefinitions: List<TableDefinition>,
        recordProfileName: Boolean,
    ): Car {
        val resolvedSource = Car.sourceOf(profile, profileCatalog.defaultProfiles.value)
        val resolvedMaps = ProfileCatalog.resolveProfileMaps(
            profile = profile,
            tableDefs = tableDefinitions,
            existingMaps = current.setup.maps,
            existingKfzwSwitch = current.setup.kfzwSwitchMaps,
        )
        val existingSettings = current.setup.settings
        val baseSetup = when {
            existingSettings == null -> bringInitialSettings(current.family, current.setup, profile)
            !recordProfileName -> current.setup
            else -> {
                val normalizedSettings = ProfileCatalog.normalizeSettingsFromProfile(
                    profile,
                    existingSettings,
                    bringDefaultDualInjection = current.family == EcuPlatform.MED17,
                ).let { normalized ->
                    if (current.family != EcuPlatform.MED17) return@let normalized
                    val dense = if (resolvedSource == Car.BUNDLED_PROFILE) {
                        normalized.withGasolineDensitiesFrom(existingSettings)
                    } else {
                        normalized
                    }
                    val brought = dense.primaryFueling
                    val kept = existingSettings.primaryFueling
                    dense.copy(
                        primaryFueling = brought.copy(
                            displacement = if (profile.bringsDisplacement) brought.displacement else kept.displacement,
                            numCylinders = if (profile.bringsCylinders) brought.numCylinders else kept.numCylinders,
                        ),
                    )
                }
                val hardware = current.setup.hardware
                val nextHardware = hardware.copy(
                    displacementUnset = hardware.displacementUnset && !profile.bringsDisplacement,
                    cylindersUnset = hardware.cylindersUnset && !profile.bringsCylinders,
                )
                current.setup.copy(settings = normalizedSettings, hardware = nextHardware)
            }
        }
        val nextSetup = baseSetup.copy(
            maps = resolvedMaps.resolvedMaps,
            kfzwSwitchMaps = resolvedMaps.resolvedKfzwSwitch,
        )
        val normDefs = current.definitions.normalized()
        val updatedLib = current.definitionLibrary.map { entry ->
            if (entry.definitions.normalized() == normDefs) {
                entry.copy(maps = nextSetup.maps, kfzwSwitchMaps = nextSetup.kfzwSwitchMaps)
            } else entry
        }
        return current.copy(
            profileName = if (recordProfileName) profile.name else current.profileName,
            profileSource = if (recordProfileName) resolvedSource else current.profileSource,
            setup = nextSetup,
            definitionLibrary = updatedLib,
        )
    }

    private fun applyDefinitionEntry(carId: String, entry: DefinitionEntry) {
        val updated = store.updateCar(carId) { it.using(entry) }
        if (_openCar.value?.id == carId) {
            _openCar.value = updated
        }
    }

    private fun isWorkingBinForRevision(car: Car, revisionNumber: Int): Boolean {
        val wb = car.workingBin?.takeIf { it.isNotEmpty() } ?: return false
        val revBin = store.revisionBin(car.id, revisionNumber)
        return runCatching { File(wb).canonicalFile == revBin.canonicalFile }.getOrDefault(false)
    }

    private fun syncOpenBinFromCar(car: Car) {
        val f = car.workingBin?.takeIf { it.isNotEmpty() }?.let(::File) ?: File("")
        if (_openBinFlow.value.path != f.path) _openBinFlow.value = f
    }

    @Volatile
    var isClosed: Boolean = false
        private set

    override fun close() {
        isClosed = true
        scope.cancel()
        runCatching { draftService.close() }
        runCatching { draftProjects.close() }
    }
}
