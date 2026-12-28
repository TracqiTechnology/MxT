package domain.model.simulator.plant

import data.adapter.PlantSimulationGateway
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.XdfParser
import data.preferences.InMemoryUiPreferencesStore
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
import domain.model.logplotter.DynoCorrectionStandard
import domain.model.logplotter.VehicleDynoProfile
import domain.port.CalibrationState
import domain.port.SimulationLogRef
import domain.session.CarSession
import kotlinx.coroutines.Dispatchers
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ui.screens.plotter.LogPlotterViewModel
import ui.screens.simulator.SimulatorToolLogsInput
import ui.screens.simulator.SimulatorViewModel
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * End-to-end persistence and cross-screen wiring tests for per-car [VehicleDynoProfile]
 * storage in `CarSetup` (`car.json`) across `LogPlotterViewModel`, `StoreCarSettingsRepository`,
 * `SimulatorViewModel` -> `PlantSimulationGateway`, and `EnginePlantCalibrator` /
 * `DynoPlantModel.predictRpmAccel`.
 */
class PersistedCarDynoProfileTest {

    private fun copyFixturesToTemp(dir: File): Pair<File, File> {
        val srcBin = File(STOCK)
        val srcXdf = File(XDF)
        assertTrue(srcBin.exists(), "Stock BIN fixture not found: ${srcBin.path}")
        assertTrue(srcXdf.exists(), "XDF fixture not found: ${srcXdf.path}")
        val tmpBin = File(dir, "fixture-${srcBin.name}").also {
            Files.copy(srcBin.toPath(), it.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        val tmpXdf = File(dir, "fixture-${srcXdf.name}").also {
            Files.copy(srcXdf.toPath(), it.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        return tmpBin to tmpXdf
    }

    @Test
    fun `Plotter dyno setup persists to car_json across store reload, syncs SimulatorViewModel gears, and supports clear and rename fallback`(
        @TempDir dir: File
    ) {
        val (stockBin, xdfFile) = copyFixturesToTemp(dir)
        val defs = xdfFile.inputStream().use { XdfParser.parseToList(it) }.second
        val tables = stockBin.inputStream().use { BinParser.parseToList(it, defs) }
        val csv = writeConstantAccelMe7Csv(File(dir, "wagon_wot.csv"))
        val storeDir = File(dir, "store")
        val dispatchers = TestDispatcherProvider(Dispatchers.Unconfined)

        // 7-speed custom wagon profile on ME7 (exposes gears 2..7 in SimulatorViewModel, then shrinks when switched to 5-speed)
        val sevenSpeedWagonProfile = VehicleDynoProfile.B5_S4.copy(
            name = "Heavy 2.7T Wagon (7-speed swap)",
            curbWeightKg = 1910.0,
            occupantCargoKg = 90.0,
            dragCoefficientCd = 0.36,
            frontalAreaM2 = 2.26,
            tireSizeSpec = "225/55R17",
            tireDiameterMm = 679.3,
            gearRatios = mapOf(
                1 to 3.750,
                2 to 2.059,
                3 to 1.417,
                4 to 1.071,
                5 to 0.857,
                6 to 0.730,
                7 to 0.590,
            ),
            finalDriveRatio = 4.375,
            correctionStandard = DynoCorrectionStandard.SAE_J1349,
        )

        var createdCarId = ""
        var baselineS4Hp = 0.0

        // Session 1: Unconfigured car name fallback ("Bob 2.7T Project" -> B5_S4 -> renamed to "2016 Audi C7.5 S6 4.0T" -> S6_C7_5),
        // then save custom profile, test gear clamping, external settings save, same-car bindCar, and persistence.
        run {
            val store = ProjectStore(storeDir)
            val controller = AppProjectController(store, dispatchers = dispatchers)
            try {
                val cust = controller.addCustomer("Bob")
                val car = controller.createCar(
                    customerId = cust.id,
                    name = "Bob 2.7T Project",
                    family = EcuPlatform.ME7,
                    stockBin = stockBin,
                    definitions = CarDefinitions(xdf = xdfFile.absolutePath),
                    profileName = null,
                    partNumber = "8D0907551M"
                )
                createdCarId = car.id
                controller.openCar(car.id)

                val r0Bin = store.revisionBin(car.id, 0)
                val fakeCal = FakeCalibrationRepository(
                    CalibrationState(
                        tables = tables,
                        tableDefinitions = defs,
                        binFile = r0Bin,
                        mapSource = r0Bin,
                        xdfSource = xdfFile,
                        readCommit = 1L
                    )
                )
                val settings = StoreCarSettingsRepository(controller, pinnedCarId = car.id)
                val workspace = StoreProjectWorkspaceRepository(
                    controller,
                    fakeCal,
                    StoreDraftRepository(controller.draftService, controller.logStore),
                    InMemoryUiPreferencesStore()
                )
                val session = CarSession(
                    context = CarContext.forCar(car),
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
                    dispatchers = dispatchers
                )
                val plotterVm = LogPlotterViewModel(session)
                val simVm = SimulatorViewModel(session)
                plotterVm.bindCar(controller.openCar.value!!)
                assertEquals(1630.0, plotterVm.uiState.value.dynoProfile.curbWeightKg, 0.1)
                assertEquals(listOf(2, 3, 4, 5, 6), simVm.uiState.value.availableGears)

                val logRef = SimulationLogRef("log-1", "sha-1", 0, csv, hack5120 = false)
                simVm.onToolLogsChanged(
                    SimulatorToolLogsInput(
                        reloads = 1,
                        customised = false,
                        selectedLogs = listOf(logRef),
                        sameEcuLogsByRevision = mapOf(0 to listOf(logRef))
                    )
                )
                baselineS4Hp = assertNotNull(simVm.uiState.value.comparison).baseResult.metrics.peakPowerHp

                // Unconfigured car rename exercises openCarName fallback (S6_C7_5 = 2035 kg, 7-speed DL501) across BOTH Simulator & Plotter:
                controller.setCarName("2016 Audi C7.5 S6 4.0T")
                plotterVm.bindCar(controller.openCar.value!!)
                assertEquals(2035.0, plotterVm.uiState.value.dynoProfile.curbWeightKg, 0.1)
                assertEquals(listOf(2, 3, 4, 5, 6, 7), simVm.uiState.value.availableGears)
                val s6FallbackHp = assertNotNull(simVm.uiState.value.comparison).baseResult.metrics.peakPowerHp
                assertTrue(s6FallbackHp > baselineS4Hp * 1.18, "Expected unconfigured S6 name fallback > 1.18 * B5 S4 ($s6FallbackHp vs $baselineS4Hp)")

                // Select 7th gear, then save a 5-speed profile externally via settings.saveDynoProfile to verify:
                // (a) SimulatorViewModel clamps selectedGear into availableGears [2..5]
                // (b) LogPlotterViewModel's reactive settings.dynoProfile collector updates uiState immediately
                simVm.selectGear(7)
                assertEquals(7, simVm.uiState.value.selectedGear)
                val fiveSpeedProfile = sevenSpeedWagonProfile.copy(
                    curbWeightKg = 1750.0,
                    gearRatios = mapOf(1 to 3.50, 2 to 2.12, 3 to 1.43, 4 to 1.03, 5 to 0.84)
                )
                settings.saveDynoProfile(fiveSpeedProfile)
                assertEquals(1750.0, plotterVm.uiState.value.dynoProfile.curbWeightKg, 0.1)
                assertEquals(listOf(2, 3, 4, 5), simVm.uiState.value.availableGears)
                assertTrue(simVm.uiState.value.selectedGear in simVm.uiState.value.availableGears)

                // Clearing via saveDynoProfile(null) reverts both Plotter and Simulator back to S6_C7_5 name fallback:
                settings.saveDynoProfile(null)
                assertEquals(2035.0, plotterVm.uiState.value.dynoProfile.curbWeightKg, 0.1)
                assertEquals(listOf(2, 3, 4, 5, 6, 7), simVm.uiState.value.availableGears)

                // Rename back to neutral name and persist final 7-speed 1910 kg wagon profile from Plotter, then re-bind same car ID:
                controller.setCarName("Bob 2.7T Project")
                plotterVm.bindCar(controller.openCar.value!!)
                simVm.selectGear(3)
                plotterVm.updateDynoProfile(sevenSpeedWagonProfile)
                plotterVm.bindCar(controller.openCar.value!!) // carChanged == false recomposition path
                assertEquals(1910.0, plotterVm.uiState.value.dynoProfile.curbWeightKg, 0.1)
                assertEquals(listOf(2, 3, 4, 5, 6, 7), simVm.uiState.value.availableGears)

                val updatedHp = assertNotNull(simVm.uiState.value.comparison).baseResult.metrics.peakPowerHp
                val liveRatio = updatedHp / baselineS4Hp
                assertTrue(
                    liveRatio in 1.13..1.22,
                    "Expected SimulatorViewModel to re-simulate immediately with persisted Plotter dyno profile ($updatedHp vs $baselineS4Hp, ratio=$liveRatio)"
                )

                simVm.close()
                plotterVm.close()
                session.close()
                workspace.close()
                settings.close()
            } finally {
                controller.close()
            }
        }

        // Session 2: Fresh ProjectStore + AppProjectController restart from disk
        run {
            val restartedStore = ProjectStore(storeDir)
            val restartedController = AppProjectController(restartedStore, dispatchers = dispatchers)
            try {
                restartedController.openCar(createdCarId)
                val car = assertNotNull(restartedController.openCar.value)
                val r0Bin = restartedStore.revisionBin(car.id, 0)
                val fakeCal = FakeCalibrationRepository(
                    CalibrationState(
                        tables = tables,
                        tableDefinitions = defs,
                        binFile = r0Bin,
                        mapSource = r0Bin,
                        xdfSource = xdfFile,
                        readCommit = 1L
                    )
                )
                val settings = StoreCarSettingsRepository(restartedController, pinnedCarId = car.id)
                val workspace = StoreProjectWorkspaceRepository(
                    restartedController,
                    fakeCal,
                    StoreDraftRepository(restartedController.draftService, restartedController.logStore),
                    InMemoryUiPreferencesStore()
                )
                val session = CarSession(
                    context = CarContext.forCar(car),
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
                    dispatchers = dispatchers
                )
                val plotterVm = LogPlotterViewModel(session)
                val simVm = SimulatorViewModel(session)
                plotterVm.bindCar(car)

                val loaded = plotterVm.uiState.value.dynoProfile
                assertEquals(1910.0, loaded.curbWeightKg, 0.1)
                assertEquals(0.36, loaded.dragCoefficientCd, 0.001)
                assertEquals(2.26, loaded.frontalAreaM2, 0.01)
                assertEquals("225/55R17", loaded.tireSizeSpec)
                assertEquals(679.3, loaded.tireDiameterMm, 0.1)
                assertEquals(4.375, loaded.finalDriveRatio, 0.001)
                assertEquals(1.071, loaded.gearRatios[4]!!, 0.001)
                assertEquals(0.590, loaded.gearRatios[7]!!, 0.001)
                assertEquals(DynoCorrectionStandard.SAE_J1349, loaded.correctionStandard)
                assertEquals(listOf(2, 3, 4, 5, 6, 7), simVm.uiState.value.availableGears)

                val logRef = SimulationLogRef("log-1", "sha-1", 0, csv, hack5120 = false)
                simVm.onToolLogsChanged(
                    SimulatorToolLogsInput(
                        reloads = 1,
                        customised = false,
                        selectedLogs = listOf(logRef),
                        sameEcuLogsByRevision = mapOf(0 to listOf(logRef))
                    )
                )
                val restartedHp = assertNotNull(simVm.uiState.value.comparison).baseResult.metrics.peakPowerHp
                assertTrue(
                    (restartedHp / baselineS4Hp) in 1.13..1.22,
                    "Expected restarted SimulatorViewModel to load persisted car.json dyno profile ($restartedHp vs $baselineS4Hp)"
                )

                simVm.close()
                plotterVm.close()
                session.close()
                workspace.close()
                settings.close()
            } finally {
                restartedController.close()
            }
        }
    }

    @Test
    fun `EnginePlantCalibrator and DynoPlantModel scale cross-gear RPM acceleration using custom and dual-final-drive totalGearRatios`(
        @TempDir dir: File
    ) {
        val (stockBin, xdfFile) = copyFixturesToTemp(dir)
        val defs = xdfFile.inputStream().use { XdfParser.parseToList(it) }.second
        val baseSnap = EcuCalibrationSnapshot.fromBin(stockBin, defs, EcuPlatform.ME7, label = "stock")
        val noVssCsv = writeConstantAccelMe7Csv(File(dir, "no_vss_g3.csv"), includeSpeed = false)
        val samples = PlantLogLoader.loadFiles(listOf(noVssCsv), EcuPlatform.ME7)

        val customGearingProfile = VehicleDynoProfile.B5_S4.copy(
            curbWeightKg = 1910.0,
            tireSizeSpec = "225/55R17",
            tireDiameterMm = 679.3,
            gearRatios = mapOf(
                1 to 3.750,
                2 to 2.059,
                3 to 1.417,
                4 to 1.071,
                5 to 0.857,
                6 to 0.730,
            ),
            finalDriveRatio = 4.375,
        )
        val customPlant = EnginePlantCalibrator.calibrate(samples, baseSnap, dynoProfile = customGearingProfile)
        // Hand-derived @ 4500 rpm, 520 Nm (dragBase=18, dragQuad=1.8, rpmK^2=20.25 -> G3 drag=54.45 Nm, net3=465.55 Nm):
        // G3/G4 = 1.417 / 1.071 = 1.32306 (r^2 = 1.75049, r^3 = 2.31601 -> G4 drag=108.23 Nm, net4=411.77 Nm):
        // G4/G3 = (411.766 / 465.55) / 1.75049 = 0.5053 (whereas hardcoded B5 S4 1.23/0.97 gives 0.5653).
        val customG4ToG3 = customPlant.dyno.predictRpmAccel(4500.0, 520.0, gear = 4) /
            customPlant.dyno.predictRpmAccel(4500.0, 520.0, gear = 3)
        assertEquals(0.5053, customG4ToG3, 0.005)

        // Dual-final-drive DQ500 (RS3_8V: G3 = 1.679 * 3.444 = 5.78248, G4 = 1.022 * 4.769 = 4.87392 -> r = 1.18641):
        // G4/G3 = (437.774 / 465.55) / 1.40757 = 0.6681 (raw pre-FD shaft ratios 1.679/1.022 would yield 0.2616).
        val med17Snap = baseSnap.copy(platform = EcuPlatform.MED17)
        val rs3Plant = EnginePlantCalibrator.calibrate(samples, med17Snap, dynoProfile = VehicleDynoProfile.RS3_8V)
        val rs3G4ToG3 = rs3Plant.dyno.predictRpmAccel(4500.0, 520.0, gear = 4) /
            rs3Plant.dyno.predictRpmAccel(4500.0, 520.0, gear = 3)
        assertEquals(0.6681, rs3G4ToG3, 0.005)
    }

    private fun writeConstantAccelMe7Csv(target: File, includeSpeed: Boolean = true): File {
        val sb = StringBuilder()
        if (includeSpeed) {
            sb.appendLine("TimeStamp,nmot,rl_w,rlsol_w,pvdks_w,pssol_w,pus_w,tans,wdkba,wped_w,ldtvm,vfil_w,gangi")
            sb.appendLine("s,U/min,%,%,mbar,mbar,mbar,Grad C,%,%,%,km/h,-")
        } else {
            sb.appendLine("TimeStamp,nmot,rl_w,rlsol_w,pvdks_w,pssol_w,pus_w,tans,wdkba,wped_w,ldtvm,gangi")
            sb.appendLine("s,U/min,%,%,mbar,mbar,mbar,Grad C,%,%,%,-")
        }
        val steps = 100
        for (i in 0..steps) {
            val t = i * 0.04
            val vMs = 20.0 + 3.50 * t
            val vKmh = vMs * 3.6
            val rpm = 3500.0 + (5950.0 - 3500.0) * (i.toDouble() / steps)
            if (includeSpeed) {
                sb.appendLine(
                    String.format(
                        Locale.US,
                        "%.2f,%.1f,190.0,190.0,2350.0,2350.0,831.6,17.0,100.0,100.0,42.0,%.2f,3",
                        t,
                        rpm,
                        vKmh
                    )
                )
            } else {
                sb.appendLine(
                    String.format(
                        Locale.US,
                        "%.2f,%.1f,190.0,190.0,2350.0,2350.0,831.6,17.0,100.0,100.0,42.0,3",
                        t,
                        rpm
                    )
                )
            }
        }
        target.writeText(sb.toString())
        return target
    }

    private companion object {
        const val STOCK = "example/me7/bin/8D0907551M-0002.bin"
        const val XDF = "example/me7/xdf/8D0907551M-20190711.xdf"
    }
}
