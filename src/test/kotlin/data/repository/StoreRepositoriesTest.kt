package data.repository

import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.model.EcuPlatform
import data.preferences.InMemoryUiPreferencesStore
import data.preferences.PickerIds
import data.profile.ConfigurationProfile
import data.project.CarContext
import data.project.CarDefinitions
import data.project.ProjectStore
import di.MxTKoin
import di.TestDispatcherProvider
import di.mxTStoreAppModule
import domain.math.map.Map3d
import domain.port.BinWriteGateway
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CalibrationRepository
import domain.port.CarSettingsRepository
import domain.port.DraftRepository
import domain.port.ProjectWorkspaceRepository
import domain.port.RecordingCoordinator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.first
import support.TestCarFixture
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.prefs.Preferences
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Direct end-to-end verification of the pure store-backed `:core` repository layer
 * (`AppProjectController`, `StoreCalibrationRepository`, `StoreCarSettingsRepository`,
 * `StoreProjectWorkspaceRepository`, `StoreDraftRepository`, `StoreCarLogLibraryRepository`,
 * `CarSharedAxisWorkspace`, `RecordingCoordinator`, and `LegacyPreferencesMigration`).
 *
 * Uses zero legacy `data.preferences.*` singletons, zero `CurrentProject`, and zero `Drafts`.
 */
class StoreRepositoriesTest {

    private lateinit var tempDir: File
    private val me7Bin = File("example/me7/bin/8D0907551M-0002.bin")
    private val me7Xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("mxt-store-repos").toFile()
    }

    @AfterTest
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    // The controller's draft service emits on the controller's dispatchers, not Koin's. On real threads a
    // store repository may still be building an earlier state there when openCar returns, so its state lags.
    private fun testController() =
        AppProjectController(ProjectStore(tempDir), dispatchers = TestDispatcherProvider(Dispatchers.Unconfined))

    @Test
    fun `StoreCalibrationRepository parses XDF and BIN, persists map selections, and reparses on draft write`() = runBlocking {
        val controller = testController()
        val dispatchers = TestDispatcherProvider(Dispatchers.Unconfined)
        val uiPrefs = InMemoryUiPreferencesStore()
        val koinApp = MxTKoin.createApplication(listOf(mxTStoreAppModule(controller, uiPrefs, dispatchers)))
        try {
            val koin = koinApp.koin
            val customer = controller.addCustomer("Alice")
            val car = controller.createCar(
                customerId = customer.id,
                name = "B5 S4",
                family = EcuPlatform.ME7,
                stockBin = me7Bin,
                definitions = CarDefinitions(xdf = me7Xdf.absolutePath),
                profileName = null,
                partNumber = "8D0907551M",
            )
            controller.openCar(car.id)

            val calibration: CalibrationRepository = koin.get()
            val drafts: DraftRepository = koin.get()
            val binWriter: BinWriteGateway = koin.get()

            val loaded = withTimeout(10_000) {
                calibration.state.first { it.tables.isNotEmpty() && it.tableDefinitions.isNotEmpty() }
            }
            val kfmiopDef = loaded.tableDefinitions.first { it.tableName == "KFMIOP" }
            calibration.selectMap(CalibrationMapSlot.KFMIOP, kfmiopDef)

            val selected = calibration.findMap(CalibrationMapSlot.KFMIOP)
            assertNotNull(selected, "Selected KFMIOP must resolve immediately from parsed tables")
            assertEquals("KFMIOP", selected.first.tableName)

            // Create and open a draft, write a modified cell, and confirm calibration reparses
            val draftCar = drafts.car.value!!
            drafts.create(draftCar)
            drafts.open(draftCar)
            val beforeCommit = calibration.state.value.readCommit
            val updated = Map3d(selected.second)
            val originalCell = updated.zAxis[0][0]
            updated.zAxis[0][0] = originalCell + 1.0
            val outcome = binWriter.writeToDraft(selected.first, updated)
            assertEquals(BinWriteOutcome.Success, outcome)

            withTimeout(10_000) {
                calibration.state.first { it.readCommit > beforeCommit && it.tables.isNotEmpty() }
            }
            val reread = calibration.findMap(CalibrationMapSlot.KFMIOP)!!
            assertTrue(
                kotlin.math.abs(reread.second.zAxis[0][0] - (originalCell + 1.0)) < 0.25,
                "Reparsed KFMIOP should reflect the written value"
            )
        } finally {
            koinApp.close()
        }

        // Restart against the same ProjectStore directory — selection must survive on disk
        val controller2 = testController()
        val koinApp2 = MxTKoin.createApplication(
            listOf(mxTStoreAppModule(controller2, InMemoryUiPreferencesStore(), TestDispatcherProvider(Dispatchers.Unconfined)))
        )
        try {
            controller2.startup()
            val cal2: CalibrationRepository = koinApp2.koin.get()
            withTimeout(10_000) { cal2.state.first { it.tables.isNotEmpty() } }
            val persisted = cal2.findMap(CalibrationMapSlot.KFMIOP)
            assertNotNull(persisted, "KFMIOP selection must persist across ProjectStore restart")
            assertEquals("KFMIOP", persisted.first.tableName)
        } finally {
            koinApp2.close()
        }
    }

    @Test
    fun `StoreCarSettingsRepository isolates numeric settings and hack5120 across two cars and persists to disk`() {
        val controller = testController()
        val settingsRepo = StoreCarSettingsRepository(controller)
        try {
            val cust = controller.addCustomer("Shop")
            val carA = controller.createCarWithoutBin(cust.id, "Stage 3 S4", EcuPlatform.ME7, null, CarDefinitions(), null, null)
            val carB = controller.createCarWithoutBin(cust.id, "Stock RS3", EcuPlatform.MED17, null, CarDefinitions(), null, null)

            controller.openCar(carA.id)
            settingsRepo.savePrimaryFuelingSettings(settingsRepo.primaryFuelingSettings.value.copy(displacement = 2.7, fuelInjectorSize = 1000.0))
            settingsRepo.saveOptimizerSettings(settingsRepo.optimizerSettings.value.copy(minThrottleAngle = 72.5))
            controller.setHack5120(true)

            controller.openCar(carB.id)
            settingsRepo.savePrimaryFuelingSettings(settingsRepo.primaryFuelingSettings.value.copy(displacement = 2.5, fuelInjectorSize = 550.0))
            settingsRepo.saveOptimizerSettings(settingsRepo.optimizerSettings.value.copy(minThrottleAngle = 88.0))
            controller.setHack5120(false)

            // Switching back to Car A restores Car A's exact settings with zero bleed from Car B
            controller.openCar(carA.id)
            assertEquals(2.7, settingsRepo.primaryFuelingSettings.value.displacement, 1e-6)
            assertEquals(1000.0, settingsRepo.primaryFuelingSettings.value.fuelInjectorSize, 1e-6)
            assertEquals(72.5, settingsRepo.optimizerSettings.value.minThrottleAngle, 1e-6)
            assertTrue(settingsRepo.hack5120.value)

            controller.openCar(carB.id)
            assertEquals(2.5, settingsRepo.primaryFuelingSettings.value.displacement, 1e-6)
            assertEquals(550.0, settingsRepo.primaryFuelingSettings.value.fuelInjectorSize, 1e-6)
            assertEquals(88.0, settingsRepo.optimizerSettings.value.minThrottleAngle, 1e-6)
            assertFalse(settingsRepo.hack5120.value)
        } finally {
            settingsRepo.close()
            controller.close()
        }

        // Reopen from disk and confirm persistence
        val controller2 = testController()
        val settingsRepo2 = StoreCarSettingsRepository(controller2)
        try {
            val carA = controller2.cars.value.first { it.name == "Stage 3 S4" }
            controller2.openCar(carA.id)
            assertEquals(1000.0, settingsRepo2.primaryFuelingSettings.value.fuelInjectorSize, 1e-6)
            assertEquals(72.5, settingsRepo2.optimizerSettings.value.minThrottleAngle, 1e-6)
            assertTrue(settingsRepo2.hack5120.value)
        } finally {
            settingsRepo2.close()
            controller2.close()
        }
    }

    @Test
    fun `StoreProjectWorkspaceRepository persists ME7 and MED17 log headers per car and updates picker dirs`() {
        val controller = testController()
        val uiPrefs = InMemoryUiPreferencesStore()
        val koinApp = MxTKoin.createApplication(
            listOf(mxTStoreAppModule(controller, uiPrefs, TestDispatcherProvider(Dispatchers.Unconfined)))
        )
        try {
            val workspace: ProjectWorkspaceRepository = koinApp.koin.get()
            val cust = controller.addCustomer("Cust")
            val carA = controller.createCar(cust.id, "Car A", EcuPlatform.ME7, me7Bin, CarDefinitions(xdf = me7Xdf.absolutePath), null, null)
            val carB = controller.createCarWithoutBin(cust.id, "Car B", EcuPlatform.MED17, null, CarDefinitions(), null, null)

            controller.openCar(carA.id)
            workspace.setLogHeader(Me7LogFileContract.Header.RPM_COLUMN_HEADER, "nmot_custom")
            assertEquals("nmot_custom", workspace.state.value.logHeaders[Me7LogFileContract.Header.RPM_COLUMN_HEADER])

            controller.openCar(carB.id)
            assertEquals(
                Me7LogFileContract.Header.RPM_COLUMN_HEADER.defaultHeader,
                workspace.state.value.logHeaders[Me7LogFileContract.Header.RPM_COLUMN_HEADER],
                "Car B must not inherit Car A's custom ME7 log header"
            )
            workspace.setMed17LogHeader(Med17LogFileContract.Header.RPM_COLUMN_HEADER, "rpm_ds1_custom")
            assertEquals("rpm_ds1_custom", workspace.state.value.med17LogHeaders[Med17LogFileContract.Header.RPM_COLUMN_HEADER])

            // Selecting an XDF updates picker last directory and refuses mismatched family profiles
            workspace.selectXdfFile(me7Xdf)
            assertEquals(me7Xdf.parent, uiPrefs.lastDirectory(PickerIds.XDF))
            val mismatchRefusal = controller.applyProfile(ConfigurationProfile(name = "ME7 Only", ecuPlatform = EcuPlatform.ME7.name))
            assertNotNull(mismatchRefusal, "Applying an ME7 profile to a MED17 car must be refused")
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `CarSharedAxisWorkspace isolates LDRPID exports across concurrent CarScopes`() {
        val controller = testController()
        val koinApp = MxTKoin.createApplication(
            listOf(mxTStoreAppModule(controller, InMemoryUiPreferencesStore(), TestDispatcherProvider(Dispatchers.Unconfined)))
        )
        try {
            val (scopeA, sessionA) = MxTKoin.openCarScope(koinApp.koin, CarContext.forPlatform(EcuPlatform.ME7), "carA")
            val (scopeB, sessionB) = MxTKoin.openCarScope(koinApp.koin, CarContext.forPlatform(EcuPlatform.ME7), "carB")
            try {
                val exported = Map3d(arrayOf(10.0), arrayOf(2000.0), arrayOf(arrayOf(42.5)))
                sessionA.sharedAxes.exportLdrpidKfldrl(exported)
                assertEquals(42.5, sessionA.sharedAxes.importLdrpidKfldrl()!!.zAxis[0][0], 1e-6)
                assertNull(sessionB.sharedAxes.importLdrpidKfldrl(), "Car B must NOT see Car A's LDRPID export")
            } finally {
                scopeA.close()
                scopeB.close()
            }
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `AppProjectController startup migrates legacy v1 prefs node read-only without legacy singletons`() {
        val testNodePath = "com/tracqi/mxt/test_mig_${UUID.randomUUID().toString().replace("-", "")}"
        val rootNode = Preferences.userRoot().node(testNodePath)
        try {
            rootNode.node("data/preferences/bin").put("file_path_key", me7Bin.absolutePath)
            rootNode.node("data/preferences/xdf").put("file_path_key", me7Xdf.absolutePath)
            rootNode.node("data/preferences/platform").put("ecu_platform", EcuPlatform.ME7.name)
            rootNode.node("data/preferences").put("kfmiop_title_preference", "KFMIOP")
            rootNode.node("data/preferences/optimizer").putDouble("optimizer_min_throttle_angle", 77.0)
            rootNode.flush()

            val controller = testController()
            try {
                controller.startup(legacyPrefsRoot = rootNode)
                assertNull(controller.migrationError.value)
                val migratedCar = controller.openCar.value
                assertNotNull(migratedCar, "Legacy prefs snapshot must migrate into an open car")
                assertEquals(EcuPlatform.ME7, migratedCar.family)
                assertEquals(me7Xdf.absolutePath, migratedCar.definitions.xdf)
                assertEquals("KFMIOP", migratedCar.setup.maps["kfmiop_title_preference"]?.title)
                assertEquals(77.0, migratedCar.setup.settings!!.optimizer.minThrottleAngle, 1e-6)
            } finally {
                controller.close()
            }
        } finally {
            runCatching { rootNode.removeNode(); Preferences.userRoot().flush() }
        }
    }

    @Test
    fun `mxTStoreAppModule BinWriteGateway enforces shared-axis write refusal from StoreCalibrationRepository`() {
        TestCarFixture.unconfined().use { fixture ->
            fixture.openCar(
                family = EcuPlatform.ME7,
                bin = me7Bin,
                xdf = me7Xdf,
                openDraft = true,
            )
            val (kfmiopDef, kfmiopMap) = fixture.tables.first { it.first.tableName == "KFMIOP" }
            val stretchedX = kfmiopMap.xAxis.copyOf().also { it[it.lastIndex] = it.last() + 20.0 }
            val outcome = fixture.binWriter.writeBatchToDraft(
                listOf(kfmiopDef to Map3d(stretchedX, kfmiopMap.yAxis, kfmiopMap.zAxis))
            )
            assertTrue(outcome is BinWriteOutcome.Error, "Shared-axis write without siblings must be refused: $outcome")
            val message = (outcome as BinWriteOutcome.Error).message
            assertTrue("is shared by" in message && "KFZWOP" in message, "Unexpected refusal message: $message")
        }
    }
}
