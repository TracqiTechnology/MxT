package data.logs

import data.model.EcuPlatform
import data.project.Car
import data.project.CarContext
import data.project.CarDefinitions
import data.project.ProjectStore
import data.repository.AppProjectController
import data.repository.StoreCarLogLibraryRepository
import di.MxTKoin
import di.TestDispatcherProvider
import domain.model.logplotter.DerivedChannelIds
import domain.model.logplotter.LogTable
import domain.model.platform.CalibrationPlatform
import domain.model.platform.CalibrationPlatformService
import domain.port.CalibrationMapSlot
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.koin.core.parameter.parametersOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import support.TestCarFixture
import ui.screens.logs.ExclusionReason
import ui.screens.logs.LogTool
import ui.screens.logs.resolveToolLogs
import ui.screens.plotter.LogPlotterViewModel
import ui.screens.plotter.PlotMode
import ui.screens.simulator.SimulatorViewModel
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class RevisionPlatformFallbackTest {
    @Test
    fun `only pressure assignments change the platform and invalidate the visible tables`() {
        TestCarFixture.unconfined().use { fixture ->
            val opened = fixture.openCar(
                bin = File("example/me7/bin/8D0907551M-0002.bin"),
                xdf = File("example/me7/xdf/8D0907551M-20190711.xdf"),
                profileName = Car.NO_PROFILE,
            )
            val calibration = fixture.calibration
            val before = calibration.state.value
            val halfPressureKfprg = before.xdfDefinitions.single {
                it.zAxis.address == 0x1BD2E && CalibrationPlatformService.me7View(it) == CalibrationPlatform.ME7_5120
            }
            calibration.selectMap(CalibrationMapSlot.KFPRG, halfPressureKfprg)
            val initial = fixture.awaitCalibrationState { it.mapSelectionVersion > before.mapSelectionVersion }
            assertEquals(CalibrationPlatform.FITS_BOTH, initial.platformPair.definition)

            val kfldrl = initial.tables.first { it.first.tableName == "KFLDRL" }.first
            calibration.selectMap(CalibrationMapSlot.KFLDRL, kfldrl)
            assertTrue(initial.tables === calibration.state.value.tables, "assigning KFLDRL preserves loaded tables")

            fixture.store.setRevisionName(opened.car.id, 0, "Original factory revision")
            assertTrue(initial.tables === calibration.state.value.tables, "renaming a revision preserves loaded tables")

            val halfPressureKfurl = initial.xdfDefinitions.single {
                it.zAxis.address == 0x1BDCA && CalibrationPlatformService.me7View(it) == CalibrationPlatform.ME7_5120
            }
            calibration.selectMap(CalibrationMapSlot.KFURL, halfPressureKfurl)
            val selected = fixture.awaitCalibrationState { it.platformPair.definition == CalibrationPlatform.ME7_5120 }
            assertEquals(CalibrationPlatform.STOCK, selected.platformPair.binary)
            assertEquals("5120 definition · stock binary", selected.platformPair.mismatchLabel)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `plotter and simulator use detected scales for stock and converted revisions`(@TempDir root: File) = runTest {
        val dispatchers = TestDispatcherProvider(StandardTestDispatcher(testScheduler))
        TestCarFixture(File(root, "project"), dispatchers).use { fixture ->
            val store = fixture.store
            val stock = File("binaries/me7/8D0907551M-0002.bin")
            val scaled = File("binaries/me7/8D0907551M-0002-5120-16bit-kfzw.bin")
            val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
            val own = fixture.openCar(
                EcuPlatform.ME7, stock, xdf, profileName = Car.NO_PROFILE,
                awaitParse = false, awaitDefinitions = false,
            )
            store.importRevision(own.car.id, scaled, "Converted", null, onTheCar = false)
            store.setActiveRevision(own.car.id, 0)
            val car = store.cars.value.single()
            val other = store.createCar(
                own.customer.id, "Comparison", EcuPlatform.ME7, scaled, CarDefinitions(xdf = xdf.absolutePath),
                profileName = Car.NO_PROFILE, partNumber = null,
            )
            assertFalse(car.hack5120For(1))
            assertFalse(other.hack5120For(0))

            fun import(logCar: Car, revision: Int, name: String, pressure: Int): StoredLog {
                val source = File(root, name).apply {
                    writeText("TIME,nmot,wdkba,ldtvm,pvdks_w,rl_w,gangi\n0,3500,98,50,$pressure,150,3\n1,3900,98,50,$pressure,150,3\n")
                }
                return assertIs<ImportResult.Imported>(fixture.logLibrary.import(logCar, revision, listOf(source)).single()).log
            }
            val ownLog = import(car, 1, "converted.csv", 900)
            val otherLog = import(other, 0, "comparison.csv", 1000)
            val context = CarContext.forCar(car)
            val (scope, _) = MxTKoin.openCarScope(fixture.koin, context)
            try {
                scope.get<LogPlotterViewModel> { parametersOf(context) }.use { plotter ->
                    plotter.bindCar(car, ownLog.id)
                    assertTrue(plotter.uiState.value.isLoadingLogs)
                    assertTrue(plotter.uiState.value.loadedTables.isEmpty())
                    advanceUntilIdle()
                    fun LogTable.boost() = channel(DerivedChannelIds.REL_BOOST_MBAR)!!.values.first()
                    assertEquals(786.75, plotter.uiState.value.tablesById.getValue(ownLog.id).boost())
                    plotter.selectPlotMode(PlotMode.AGGREGATE_SETS)
                    val cohort = plotter.uiState.value.cohorts.first().copy(revisions = setOf(1), otherCarIds = setOf(other.id))
                    plotter.updateCohort(cohort)
                    assertTrue(plotter.uiState.value.isLoadingCohorts)
                    advanceUntilIdle()
                    val comparison = plotter.uiState.value.allCohortTablesById.getValue("${other.id}/${otherLog.id}")
                    assertEquals(986.75, comparison.boost())
                }
                scope.get<SimulatorViewModel> { parametersOf(context) }.use { simulator ->
                    advanceUntilIdle()
                    assertEquals(
                        mapOf("rev-0" to false, "rev-1" to true),
                        simulator.uiState.value.binChoices.filter { it.id.startsWith("rev-") }.associate { it.id to it.hack5120 },
                    )
                }
            } finally {
                scope.close()
            }
        }
    }

    @Test
    fun `unassigned logs use the open revision fallback when its BIN cannot tell`(@TempDir root: File) {
        val store = ProjectStore(File(root, "project"))
        val customer = store.addCustomer("Shop")
        val car = store.createCar(
            customer.id, "551M without a definition", EcuPlatform.ME7,
            File("binaries/me7/8D0907551M-0002.bin"), CarDefinitions(),
            profileName = Car.NO_PROFILE, partNumber = null,
        )
        val opened = store.updateCar(car.id) {
            it.copy(workingBin = store.revisionBin(car.id, 0).absolutePath, draftHack5120 = true)
        }
        val scheduler = TestCoroutineScheduler()
        AppProjectController(store).use { projects ->
            StoreCarLogLibraryRepository(projects, TestDispatcherProvider(StandardTestDispatcher(scheduler))).use { logs ->
                logs.resolvedRevisionHack5120(opened)
                scheduler.advanceUntilIdle()
                assertEquals(false, logs.resolvedRevisionHack5120(opened)[0], "the revision retains stock scale")
                assertEquals(false, logs.resolvedRevisionHack5120(opened)[-1], "unassigned follows the open BIN")
            }
        }
    }

    @Test
    fun `the analyzer and automatic pool use each revision BIN when its log cannot tell`(@TempDir root: File) {
        val store = ProjectStore(File(root, "project"))
        val customer = store.addCustomer("Shop")
        val stock = File("binaries/me7/8D0907551M-0002.bin")
        val scaled = File("binaries/me7/8D0907551M-0002-5120-16bit-kfzw.bin")
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
        val car = store.createCar(
            customer.id, "551M", EcuPlatform.ME7, stock, CarDefinitions(xdf = xdf.absolutePath),
            profileName = Car.NO_PROFILE, partNumber = null,
        )
        store.importRevision(car.id, scaled, "Converted", null, onTheCar = false)
        store.setActiveRevision(car.id, 0)
        val projectCar = store.cars.value.single()
        assertFalse(projectCar.hack5120For(1))

        val scheduler = TestCoroutineScheduler()
        val parsedFallbacks = mutableMapOf<String, Boolean>()
        val analyzer = RevisionLogAnalyzer(fileAnalyzer = { file, kind, headers, half ->
            parsedFallbacks[file.name] = half
            BoostAgreement.extractLogBoost(file, kind, headers, half)
        })
        AppProjectController(store).use { projects ->
            StoreCarLogLibraryRepository(projects, TestDispatcherProvider(StandardTestDispatcher(scheduler)), analyzer = analyzer).use { logs ->
                fun import(revision: Int, name: String, pressure: Int, baro: Int? = null): StoredLog {
                    val source = File(root, name).apply {
                        writeText(buildString {
                            appendLine("TIME,nmot,wdkba,ldtvm,pvdks_w,rl_w,gangi" + if (baro == null) "" else ",pus_w")
                            repeat(32) { i ->
                                appendLine("$i,${3500 + i % 4 * 400},98,50,$pressure,150,3" + if (baro == null) "" else ",$baro")
                            }
                        })
                    }
                    return assertIs<ImportResult.Imported>(logs.import(projectCar, revision, listOf(source)).single()).log
                }
                // Neither file has baro. The logs represent equivalent physical boost.
                val normalLog = import(0, "normal.csv", 1800)
                val scaledLog = import(1, "converted.csv", 900)
                val before = logs.changes.value
                assertFalse(1 in logs.resolvedRevisionHack5120(projectCar), "the cold answer is pending")
                assertFalse(logs.analysisSnapshot(projectCar).ready)
                assertTrue(parsedFallbacks.isEmpty())

                scheduler.advanceUntilIdle()
                assertTrue(logs.changes.value > before)
                assertEquals(true, logs.resolvedRevisionHack5120(projectCar)[1])
                val snapshot = logs.analysisSnapshot(projectCar)
                assertTrue(snapshot.ready)
                assertEquals(mapOf(normalLog.file.name to false, scaledLog.file.name to true), parsedFallbacks)
                assertEquals(setOf(786.75), snapshot.boostCells.getValue(scaledLog.id).values.flatMap { it.asList() }.toSet())
                assertTrue(scaledLog.id !in snapshot.halfScale, "this log depends on the revision fallback")

                val pooled = resolveToolLogs(projectCar, LogTool.LDRPID, logs)
                assertEquals(listOf(normalLog.id), pooled.logs.map { it.id })
                assertEquals(ExclusionReason.SCALE_DIFFERS, pooled.revisionExclusionReasons[1])

                val ambiguous = import(1, "ambiguous.csv", 900, baro = 575)
                val altitude = import(1, "normal-at-altitude.csv", 1800, baro = 650)
                logs.analysisSnapshot(projectCar)
                scheduler.advanceUntilIdle()
                val withBaro = logs.analysisSnapshot(projectCar)
                assertTrue(withBaro.ready)
                assertTrue(ambiguous.id !in withBaro.halfScale)
                assertEquals(false, withBaro.halfScale[altitude.id])
                assertEquals(setOf(650.0), withBaro.boostCells.getValue(ambiguous.id).values.flatMap { it.asList() }.toSet())
                assertEquals(setOf(1150.0), withBaro.boostCells.getValue(altitude.id).values.flatMap { it.asList() }.toSet())

            }
        }
    }
}
