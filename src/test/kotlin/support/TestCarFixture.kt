package support

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import data.preferences.InMemoryUiPreferencesStore
import data.profile.ConfigurationProfile
import data.profile.ProfileCatalog
import data.project.Car
import data.project.CarDefinitions
import data.project.CarSetup
import data.project.Customer
import data.project.ProjectStore
import data.project.draft.Draft
import data.project.draft.DraftCar
import data.repository.AppProjectController
import data.repository.CarSharedAxisWorkspace
import data.repository.PinnedCalibrationRepositoryView
import data.repository.StoreCalibrationRepository
import di.CarScopeOwner
import di.LocalMxTKoin
import di.MxTKoin
import di.mxTStoreAppModule
import domain.math.map.Map3d
import domain.port.BinWriteGateway
import domain.port.CalibrationMapSlot
import domain.port.CalibrationRepository
import domain.port.CalibrationState
import domain.port.CarLogLibraryRepository
import domain.port.CarSettingsRepository
import domain.port.DispatcherProvider
import domain.port.DraftRepository
import domain.port.ProjectWorkspaceRepository
import domain.port.RecordingCoordinator
import domain.port.SharedAxisWorkspace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.koin.core.Koin
import org.koin.core.KoinApplication
import org.koin.core.module.Module
import org.koin.dsl.module
import java.io.Closeable
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

/**
 * Isolated, zero-singleton test fixture backed by a temporary [ProjectStore],
 * [AppProjectController], [InMemoryUiPreferencesStore], and pure [mxTStoreAppModule].
 *
 * Replaces `GlobalTestStateSnapshot`, `CurrentProject`, `Drafts`, `ProfileManager`,
 * `data.preferences.*`, and global parser collectors across all unit, Compose UI, and replay tests.
 */
class TestCarFixture(
    val root: File = Files.createTempDirectory("mxt-test-fixture-").toFile(),
    dispatchers: DispatcherProvider = AppDispatchers,
    val uiPrefs: InMemoryUiPreferencesStore = InMemoryUiPreferencesStore(),
    extraModules: List<Module> = emptyList(),
    sharedAxisOverride: CarSharedAxisWorkspace? = null,
    private val deleteRootOnClose: Boolean = true,
) : Closeable {

    private var r0RegisteredWithGuard: Boolean = false

    val store: ProjectStore = ProjectStore(root)
    val controller: AppProjectController = AppProjectController(store, dispatchers = dispatchers)

    private val modules: List<Module> = buildList {
        add(
            mxTStoreAppModule(
                controller = controller,
                uiPreferences = uiPrefs,
                dispatchers = dispatchers,
            )
        )
        if (sharedAxisOverride != null) {
            add(module {
                scope<CarScopeOwner> {
                    scoped<SharedAxisWorkspace> { sharedAxisOverride }
                }
            })
        }
        addAll(extraModules)
    }

    val koinApp: KoinApplication = MxTKoin.createApplication(modules = modules, allowOverride = true)
    val koin: Koin get() = koinApp.koin

    val calibration: CalibrationRepository get() = koin.get()
    val storeCalibration: StoreCalibrationRepository get() = koin.get()
    val settings: CarSettingsRepository get() = koin.get()
    val workspace: ProjectWorkspaceRepository get() = koin.get()
    val drafts: DraftRepository get() = koin.get()
    val binWriter: BinWriteGateway get() = koin.get()
    val logLibrary: CarLogLibraryRepository get() = koin.get()
    val recorder: RecordingCoordinator get() = koin.get()

    val openCar: Car? get() = controller.openCar.value
    val openCustomer: Customer? get() = controller.openCustomer.value
    val tables: List<Pair<TableDefinition, Map3d>> get() = calibration.state.value.tables
    val defs: List<TableDefinition> get() = calibration.state.value.tableDefinitions

    data class OpenedCar(
        val customer: Customer,
        val car: Car,
        val r0Bin: File?,
        val r0Sha256: String?,
        val draftCar: DraftCar?,
        val draft: Draft?,
    ) {
        val activeBin: File? get() = draft?.binFile ?: r0Bin
    }

    fun ensureCustomer(name: String = "You", email: String? = null): Customer =
        store.customers.value.firstOrNull { it.name == name } ?: controller.addCustomer(name, email)

    /**
     * Creates a car in [store], opens it in [controller], optionally creates and opens a draft
     * (registering R0 with [DraftR0Guard]), and optionally awaits table parsing when both BIN and
     * a definition source are supplied.
     */
    fun openCar(
        family: EcuPlatform = EcuPlatform.ME7,
        bin: File? = null,
        xdf: File? = null,
        kp: File? = null,
        a2l: File? = null,
        winOlsCsv: File? = null,
        carName: String = "Test car",
        customerName: String = "You",
        profileName: String? = null,
        partNumber: String? = null,
        setup: CarSetup = CarSetup(),
        openDraft: Boolean = false,
        awaitParse: Boolean = bin != null && (xdf != null || kp != null || a2l != null || winOlsCsv != null),
        awaitDefinitions: Boolean = (xdf != null || kp != null || a2l != null || winOlsCsv != null),
        timeoutMs: Long = 60_000L,
    ): OpenedCar {
        val customer = ensureCustomer(customerName)
        val definitions = CarDefinitions(
            xdf = xdf?.absolutePath,
            kp = kp?.absolutePath,
            a2l = a2l?.absolutePath,
            winOlsCsv = winOlsCsv?.absolutePath,
        )
        val car = if (bin != null && bin.isFile) {
            controller.createCar(
                customerId = customer.id,
                name = carName,
                family = family,
                stockBin = bin,
                definitions = definitions,
                profileName = profileName,
                partNumber = partNumber,
                workingBin = bin,
                setup = setup,
            )
        } else {
            controller.createCarWithoutBin(
                customerId = customer.id,
                name = carName,
                family = family,
                workingBin = bin?.absolutePath,
                definitions = definitions,
                profileName = profileName,
                partNumber = partNumber,
                setup = setup,
            )
        }
        controller.openCustomer(customer.id)
        controller.openCar(car.id)

        val r0 = if (car.revisions.isNotEmpty()) {
            store.revisionBin(car.id, 0).also {
                r0RegisteredWithGuard = true
                DraftR0Guard.register(it, cleanup = if (deleteRootOnClose) root else null)
            }
        } else null
        val r0Hash = r0?.takeIf { it.isFile }?.let(::sha256)

        var draftCar: DraftCar? = null
        var draft: Draft? = null
        if (openDraft && car.revisions.isNotEmpty()) {
            val dc = DraftCar(car.id, store.carDir(car.id))
            val d = drafts.create(dc)
            drafts.open(dc)
            draftCar = dc
            draft = d
        }

        if (awaitParse) {
            val expectedBin = draft?.binFile
                ?: controller.openCar.value?.workingBin?.takeIf { it.isNotEmpty() }?.let(::File)
                ?: r0
            awaitCalibrationState(timeoutMs) { s ->
                s.tables.isNotEmpty() && (expectedBin == null || sameFile(s.mapSource, expectedBin))
            }
        } else if (awaitDefinitions) {
            awaitCalibrationState(timeoutMs) { s -> s.tableDefinitions.isNotEmpty() }
        }

        return OpenedCar(
            customer = customer,
            car = controller.openCar.value ?: car,
            r0Bin = r0,
            r0Sha256 = r0Hash,
            draftCar = draftCar,
            draft = draft,
        )
    }

    /** Creates and opens a draft on the currently open car, awaiting BIN re-parse if definitions are loaded. */
    fun openDraft(fromParent: Int? = null, awaitParse: Boolean = true, timeoutMs: Long = 60_000L): Draft {
        val car = requireNotNull(openCar) { "No car open in TestCarFixture" }
        val dc = DraftCar(car.id, store.carDir(car.id))
        val draft = drafts.create(dc, fromParent)
        drafts.open(dc)
        if (awaitParse && calibration.state.value.tableDefinitions.isNotEmpty()) {
            awaitCalibrationState(timeoutMs) { s ->
                s.tables.isNotEmpty() && sameFile(s.mapSource, draft.binFile)
            }
        }
        return draft
    }

    /**
     * Waits until the calibration meets [predicate], and until the open car's own view of it does too. The pages read
     * that view, and the repository publishes to it only after its own state.
     */
    fun awaitCalibrationState(
        timeoutMs: Long = 60_000L,
        predicate: (CalibrationState) -> Boolean,
    ): CalibrationState = runBlocking {
        withTimeout(timeoutMs) {
            val state = calibration.state.first(predicate)
            val car = openCar
            val store = calibration as? StoreCalibrationRepository
            if (car != null && store != null) {
                PinnedCalibrationRepositoryView(store, controller, car.id).use { it.state.first(predicate) }
            }
            state
        }
    }

    fun awaitTables(
        timeoutMs: Long = 60_000L,
        predicate: (List<Pair<TableDefinition, Map3d>>) -> Boolean = { it.isNotEmpty() },
    ): List<Pair<TableDefinition, Map3d>> =
        awaitCalibrationState(timeoutMs) { predicate(it.tables) }.tables

    fun awaitDefs(
        timeoutMs: Long = 60_000L,
        predicate: (List<TableDefinition>) -> Boolean = { it.isNotEmpty() },
    ): List<TableDefinition> =
        awaitCalibrationState(timeoutMs) { predicate(it.tableDefinitions) }.tableDefinitions

    fun selectMap(slot: CalibrationMapSlot, definition: TableDefinition) {
        calibration.selectMap(slot, definition)
    }

    fun clearMap(slot: CalibrationMapSlot) {
        val car = openCar ?: return
        controller.updateCarSetup(car.id) { setup ->
            setup.copy(maps = setup.maps - slot.storageKey)
        }
    }

    fun findMap(slot: CalibrationMapSlot): Pair<TableDefinition, Map3d>? =
        calibration.findMap(slot)

    fun applyProfile(profile: ConfigurationProfile): String? =
        controller.applyProfile(profile, calibration.state.value.tableDefinitions)

    fun applyBundledProfile(resourcePath: String): ConfigurationProfile {
        val profile = loadProfileResource(resourcePath)
        val refusal = applyProfile(profile)
        check(refusal == null) { "Profile $resourcePath refused: $refusal" }
        return profile
    }

    @Composable
    fun ProvideKoin(content: @Composable () -> Unit) {
        CompositionLocalProvider(LocalMxTKoin provides koin, content = content)
    }

    override fun close() {
        runCatching { koinApp.close() }
        if (deleteRootOnClose && !r0RegisteredWithGuard) {
            root.walkBottomUp().forEach {
                it.setWritable(true)
                it.delete()
            }
        }
    }

    companion object {
        private val profileJson = Json { ignoreUnknownKeys = true }

        /** Fast synchronous fixture using [Dispatchers.Unconfined] for unit & non-UI tests. */
        fun unconfined(
            root: File = Files.createTempDirectory("mxt-test-unconfined-").toFile(),
            sharedAxisOverride: CarSharedAxisWorkspace? = null,
            deleteRootOnClose: Boolean = true,
        ): TestCarFixture = TestCarFixture(
            root = root,
            dispatchers = object : DispatcherProvider {
                override val main = Dispatchers.Unconfined
                override val io = Dispatchers.Unconfined
                override val default = Dispatchers.Unconfined
            },
            sharedAxisOverride = sharedAxisOverride,
            deleteRootOnClose = deleteRootOnClose,
        )

        fun loadProfileResource(resourcePath: String): ConfigurationProfile {
            val stream = TestCarFixture::class.java.getResourceAsStream(resourcePath)
                ?: error("Bundled profile resource not found: $resourcePath")
            return stream.bufferedReader().use {
                profileJson.decodeFromString(ConfigurationProfile.serializer(), it.readText())
            }
        }

        fun bundledProfiles(): List<ConfigurationProfile> = ProfileCatalog.loadBundledProfiles()

        fun sha256(file: File): String =
            MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }

        fun sameFile(a: File?, b: File?): Boolean {
            if (a == null || b == null) return false
            return runCatching { a.canonicalFile == b.canonicalFile }.getOrDefault(a.absolutePath == b.absolutePath)
        }
    }
}
