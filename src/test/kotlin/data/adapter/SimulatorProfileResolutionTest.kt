package data.adapter

import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.XdfParser
import data.preferences.InMemoryUiPreferencesStore
import data.project.Car
import data.project.CarContext
import data.project.CarDefinitions
import data.project.ProjectStore
import data.repository.AppProjectController
import data.repository.StoreCarSettingsRepository
import data.repository.StoreDraftRepository
import data.repository.StoreProjectWorkspaceRepository
import di.FakeBinWriteGateway
import di.FakeCalibrationExportGateway
import di.FakeCalibrationRepository
import di.FakeLogPlotterRepository
import di.FakeLogSessionRepository
import di.FakeLoggerGateway
import di.FakeSharedAxisWorkspace
import di.TestDispatcherProvider
import domain.port.CalibrationState
import domain.port.SimulationLogRef
import domain.session.CarSession
import kotlinx.coroutines.Dispatchers
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ui.screens.simulator.SimulatorToolLogsInput
import ui.screens.simulator.SimulatorViewModel
import java.io.File
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SimulatorProfileResolutionTest {

    @Test
    fun `Simulate uses the car's applied user profile when a bundled profile shares its name`(@TempDir dir: File) {
        val srcBin = File(STOCK)
        val srcXdf = File(XDF)
        assertTrue(srcBin.exists(), "Stock BIN missing: ${srcBin.path}")
        assertTrue(srcXdf.exists(), "XDF missing: ${srcXdf.path}")
        val binCopy = srcBin.copyTo(File(dir, "stock.bin"), overwrite = true)
        val xdfCopy = srcXdf.copyTo(File(dir, "def.xdf"), overwrite = true)
        val defs = xdfCopy.inputStream().use { XdfParser.parseToList(it) }.second
        val tables = binCopy.inputStream().use { BinParser.parseToList(it, defs) }
        val logCsv = writeMinimalMe7WotLog(File(dir, "wot.csv"))

        val store = ProjectStore(File(dir, "store"))
        val dispatchers = TestDispatcherProvider(Dispatchers.Unconfined)
        val controller = AppProjectController(store, dispatchers = dispatchers)
        try {
            val bundled = controller.defaultProfiles.value.first { it.ecuPlatform == EcuPlatform.ME7.name }
            val bundledDisp = bundled.primaryFueling.displacement
            val userDisp = 3.6
            assertTrue(kotlin.math.abs(bundledDisp - userDisp) > 0.5, "Expected distinct displacement from bundled $bundledDisp")
            val userProfile = bundled.copy(
                primaryFueling = bundled.primaryFueling.copy(displacement = userDisp),
            )
            controller.profileCatalog.addUserProfile(userProfile)

            val cust = controller.addCustomer("Shop")
            val car = controller.createCar(
                customerId = cust.id,
                name = "Stroked S4",
                family = EcuPlatform.ME7,
                stockBin = binCopy,
                definitions = CarDefinitions(xdf = xdfCopy.absolutePath),
                profileName = Car.NO_PROFILE,
                partNumber = "8D0907551M",
            )
            controller.openCar(car.id)
            assertEquals(null, controller.applyProfile(userProfile, defs))
            assertEquals(Car.USER_PROFILE, controller.openCar.value!!.profileSource)

            val r0Bin = store.revisionBin(car.id, 0)
            val fakeCal = FakeCalibrationRepository(
                CalibrationState(
                    tables = tables,
                    tableDefinitions = defs,
                    binFile = r0Bin,
                    mapSource = r0Bin,
                    xdfSource = xdfCopy,
                    readCommit = 1L,
                )
            )
            val settings = StoreCarSettingsRepository(controller, pinnedCarId = car.id)
            val workspace = StoreProjectWorkspaceRepository(
                controller,
                fakeCal,
                StoreDraftRepository(controller.draftService, controller.logStore),
                InMemoryUiPreferencesStore(),
            )
            val session = CarSession(
                context = CarContext.forCar(controller.openCar.value!!),
                calibration = fakeCal,
                binWriter = FakeBinWriteGateway(),
                settings = settings,
                logs = FakeLogSessionRepository(),
                sharedAxes = FakeSharedAxisWorkspace(),
                workspace = workspace,
                simulator = PlantSimulationGateway(),
                plotter = FakeLogPlotterRepository(),
                loggerGateway = FakeLoggerGateway(),
                exporter = FakeCalibrationExportGateway(),
                dispatchers = dispatchers,
            )
            val simVm = SimulatorViewModel(session)
            try {
                val logRef = SimulationLogRef("log-1", "sha-1", 0, logCsv, hack5120 = false)
                simVm.onToolLogsChanged(
                    SimulatorToolLogsInput(
                        reloads = 1,
                        customised = false,
                        selectedLogs = listOf(logRef),
                        sameEcuLogsByRevision = mapOf(0 to listOf(logRef)),
                    )
                )
                val userComparison = assertNotNull(simVm.uiState.value.comparison)
                assertEquals(
                    userDisp,
                    userComparison.plant.airflow.displacementLiters,
                    0.01,
                    "Expected Simulate to use the user profile's displacement ($userDisp L), not the bundled profile ($bundledDisp L)"
                )

                // Switching the same car back to the bundled profile of the same name must use the bundled displacement:
                assertEquals(null, controller.applyProfile(bundled, defs))
                assertEquals(Car.BUNDLED_PROFILE, controller.openCar.value!!.profileSource)
                val bundledComparison = assertNotNull(simVm.uiState.value.comparison)
                assertEquals(
                    bundledDisp,
                    bundledComparison.plant.airflow.displacementLiters,
                    0.01,
                    "Expected Simulate to follow the bundled profile when profileSource is BUNDLED_PROFILE"
                )
            } finally {
                simVm.close()
                session.close()
                workspace.close()
                settings.close()
            }
        } finally {
            controller.close()
        }
    }

    private fun writeMinimalMe7WotLog(target: File): File {
        val sb = StringBuilder()
        sb.appendLine("TimeStamp,nmot,rl_w,rlsol_w,pvdks_w,pssol_w,pus_w,tans,wdkba,wped_w,ldtvm,gangi")
        sb.appendLine("s,U/min,%,%,mbar,mbar,mbar,Grad C,%,%,%,-")
        for (i in 0..80) {
            val t = i * 0.05
            val rpm = 3000.0 + i * 40.0
            sb.appendLine(
                String.format(
                    Locale.US,
                    "%.2f,%.1f,180.0,180.0,2200.0,2200.0,1000.0,25.0,100.0,100.0,60.0,3",
                    t,
                    rpm,
                )
            )
        }
        target.writeText(sb.toString())
        return target
    }

    private companion object {
        const val STOCK = "example/me7/bin/8D0907551M-0002.bin"
        const val XDF = "example/me7/xdf/8D0907551M-20190711.xdf"
    }
}
