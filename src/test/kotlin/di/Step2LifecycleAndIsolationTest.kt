package di

import data.contract.Me7LogFileContract
import data.logger.LogSample
import data.logger.LogSession
import data.logger.LogVariable
import data.logger.LoggerConfig
import data.logger.LoggerManager
import data.logger.LoggerStatus
import data.model.EcuPlatform
import data.project.CarContext
import data.project.CarDefinitions
import data.project.ProjectStore
import data.project.draft.DraftCar
import data.repository.AppProjectController
import data.repository.PinnedCalibrationRepositoryView
import data.repository.StoreCarSettingsRepository
import data.repository.StoreProjectWorkspaceRepository
import domain.port.CalibrationMapSlot
import domain.port.CalibrationRepository
import domain.port.CarSettingsRepository
import domain.port.DispatcherProvider
import domain.port.KfmiopSettings
import domain.port.ProjectWorkspaceRepository
import domain.port.RecordingCoordinator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import support.TestCarFixture
import ui.screens.optimizer.OptimizerToolLogsInput
import ui.screens.optimizer.OptimizerViewModel
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Verifies Step 2 invariants:
 * - [RecordingCoordinator.request] on `Reason.QUIT` disconnects off-thread without blocking the
 *   calling UI thread, confines callback execution to `dispatchers.main`, and deduplicates rapid quits.
 * - [DraftService] routes background work through its injected [DispatcherProvider] (verified via
 *   dispatch counts and pre-`advanceUntilIdle()` deferral).
 * - Per-`CarScope` [PinnedCalibrationRepositoryView], [StoreCarSettingsRepository], and
 *   [StoreProjectWorkspaceRepository] stay pinned across car switches for all read/write methods,
 *   stop collecting on `close()`, and honor Koin `onClose` handlers directly.
 * - [OptimizerViewModel] delegates XDF patch and HTML report export strictly through
 *   [domain.port.CalibrationExportGateway] with full payload and error propagation.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Step2LifecycleAndIsolationTest {

    private class CountingDispatcher(
        private val delegate: CoroutineDispatcher,
    ) : CoroutineDispatcher() {
        val dispatchCount = AtomicInteger(0)
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            dispatchCount.incrementAndGet()
            delegate.dispatch(context, block)
        }
    }

    private class SlowDisconnectLogger : LoggerManager {
        val disconnectEntered = CountDownLatch(1)
        val allowDisconnectToFinish = CompletableDeferred<Unit>()
        val disconnectCount = AtomicInteger(0)

        private val _status = MutableStateFlow(LoggerStatus.CONNECTED)
        override val status: StateFlow<LoggerStatus> = _status
        private val _statusMessage = MutableStateFlow("")
        override val statusMessage: StateFlow<String> = _statusMessage
        private val _samples = MutableSharedFlow<LogSample>(extraBufferCapacity = 1)
        override val samples: SharedFlow<LogSample> = _samples
        private val _variables = MutableStateFlow<List<LogVariable>>(emptyList())
        override val variables: StateFlow<List<LogVariable>> = _variables
        private val _session = MutableStateFlow<LogSession?>(null)
        override val session: StateFlow<LogSession?> = _session

        override suspend fun connect(config: LoggerConfig) = Unit
        override suspend fun startLogging() = Unit
        override suspend fun stopLogging() = Unit
        override suspend fun disconnect() {
            disconnectCount.incrementAndGet()
            disconnectEntered.countDown()
            allowDisconnectToFinish.await()
            _status.value = LoggerStatus.DISCONNECTED
        }
    }

    @Test
    fun `RecordingCoordinator QUIT disconnects asynchronously without blocking caller thread, confines callback to main, and deduplicates rapid quits`() {
        val mainRan = AtomicBoolean(false)
        val quitActionCalls = AtomicInteger(0)
        val mainThreadName = AtomicReference<String>()
        val mainDone = CountDownLatch(1)
        val mainExec = Executors.newSingleThreadExecutor { r -> Thread(r, "step2-main-edt") }
        val bgExec = Executors.newSingleThreadExecutor { r -> Thread(r, "step2-bg-worker") }
        val dispatchers = object : DispatcherProvider {
            override val main: CoroutineDispatcher = mainExec.asCoroutineDispatcher()
            override val io: CoroutineDispatcher = bgExec.asCoroutineDispatcher()
            override val default: CoroutineDispatcher = bgExec.asCoroutineDispatcher()
        }
        val coordinator = RecordingCoordinator(
            projects = FakeAppProjectRepository(),
            logs = FakeCarLogLibraryRepository(),
            dispatchers = dispatchers,
        )
        try {
            val logger = SlowDisconnectLogger()
            coordinator.getOrCreateLogger("car-1") { logger }

            // request(Reason.QUIT) must return immediately without blocking for disconnect()!
            val startNs = System.nanoTime()
            coordinator.request(RecordingCoordinator.Reason.QUIT) {
                mainRan.set(true)
                mainThreadName.set(Thread.currentThread().name)
                quitActionCalls.incrementAndGet()
                mainDone.countDown()
            }
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            assertTrue(elapsedMs < 250L, "request(Reason.QUIT) blocked caller thread for ${elapsedMs}ms")
            assertFalse(mainRan.get(), "Quit action must not run before disconnectAll completes")

            // A second concurrent QUIT while disconnect is in flight must be deduplicated.
            coordinator.request(RecordingCoordinator.Reason.QUIT) {
                quitActionCalls.incrementAndGet()
            }

            assertTrue(logger.disconnectEntered.await(5, TimeUnit.SECONDS), "disconnectAll never started")
            logger.allowDisconnectToFinish.complete(Unit)

            assertTrue(mainDone.await(5, TimeUnit.SECONDS), "Quit action never fired after disconnect")
            val drain = CountDownLatch(1)
            mainExec.execute { drain.countDown() }
            assertTrue(drain.await(5, TimeUnit.SECONDS))

            assertTrue(
                mainThreadName.get()?.startsWith("step2-main-edt") == true,
                "QUIT callback must run on dispatchers.main, got ${mainThreadName.get()}"
            )
            assertEquals(1, quitActionCalls.get(), "Duplicate concurrent QUIT must only invoke action once")
            assertEquals(1, logger.disconnectCount.get(), "disconnect() must be called once")
            assertEquals(LoggerStatus.DISCONNECTED, logger.status.value)
        } finally {
            coordinator.close()
            mainExec.shutdownNow()
            bgExec.shutdownNow()
        }
    }

    @Test
    fun `DraftService uses injected DispatcherProvider rather than hardcoded Dispatchers`(@TempDir dir: File) =
        runTest {
            val defaultCounter = CountingDispatcher(StandardTestDispatcher(testScheduler))
            val ioCounter = CountingDispatcher(StandardTestDispatcher(testScheduler))
            val mainCounter = CountingDispatcher(StandardTestDispatcher(testScheduler))
            val dispatchers = object : DispatcherProvider {
                override val main: CoroutineDispatcher = mainCounter
                override val io: CoroutineDispatcher = ioCounter
                override val default: CoroutineDispatcher = defaultCounter
            }
            val store = ProjectStore(File(dir, "store"))
            val controller = AppProjectController(store, dispatchers = dispatchers)
            try {
                val customer = store.addCustomer("You")
                val bin = File(dir, "stock.bin").apply { writeBytes(ByteArray(64) { 7 }) }
                val car = store.createCar(customer.id, "ME7", EcuPlatform.ME7, bin, CarDefinitions(), null, null)
                controller.openCar(car.id)
                testScheduler.advanceUntilIdle()

                val dispatchesBefore = defaultCounter.dispatchCount.get()
                val draftCar = DraftCar(car.id, controller.carDir(car.id))
                val draft = controller.draftService.create(draftCar, fromParent = 0)
                // Because DraftService.state uses WhileSubscribed/Eagerly on injected dispatchers.default,
                // current.value must NOT have propagated yet before testScheduler advances!
                assertNull(
                    controller.draftService.current.value,
                    "DraftService.current updated synchronously — injected dispatchers.default was bypassed!"
                )
                assertTrue(
                    defaultCounter.dispatchCount.get() > dispatchesBefore,
                    "DraftService must dispatch state recomputation on injected dispatchers.default"
                )
                testScheduler.advanceUntilIdle()
                assertEquals(1, draft.number)
                assertEquals(draft.binFile.canonicalFile, controller.draftService.current.value?.binFile?.canonicalFile)
            } finally {
                controller.close()
            }
        }

    @Test
    fun `CarScope pins calibration, settings, and workspace to its car across car switches and closes cleanly`(@TempDir dir: File) {
        val xdfA = File(dir, "a.xdf").apply {
            writeText(
                """
                <XDFFORMAT version="1.60"><XDFTABLE uniqueid="0x1"><title>KFMIOP</title><description>A</description>
                <XDFAXIS id="x" uniqueid="0x0"><EMBEDDEDDATA mmedaddress="0x08" mmedelementsizebits="8" mmedcolcount="2"/><indexcount>2</indexcount><units>%</units><MATH equation="X"><VAR id="X"/></MATH></XDFAXIS>
                <XDFAXIS id="y" uniqueid="0x0"><EMBEDDEDDATA mmedaddress="0x04" mmedelementsizebits="8" mmedrowcount="2"/><indexcount>2</indexcount><units>rpm</units><MATH equation="X"><VAR id="X"/></MATH></XDFAXIS>
                <XDFAXIS id="z"><EMBEDDEDDATA mmedaddress="0x10" mmedelementsizebits="8" mmedrowcount="2" mmedcolcount="2"/><units>%</units><MATH equation="X"><VAR id="X"/></MATH></XDFAXIS>
                </XDFTABLE></XDFFORMAT>
                """.trimIndent()
            )
        }
        val binA = File(dir, "a.bin").apply { writeBytes(ByteArray(64) { 11 }) }
        val binB = File(dir, "b.bin").apply { writeBytes(ByteArray(64) { 22 }) }

        TestCarFixture.unconfined(root = File(dir, "store")).use { fixture ->
            val customer = fixture.ensureCustomer("You")
            val carA = fixture.store.createCar(customer.id, "Car A", EcuPlatform.ME7, binA, CarDefinitions(xdf = xdfA.absolutePath), null, null)
            val carB = fixture.store.createCar(customer.id, "Car B", EcuPlatform.ME7, binB, CarDefinitions(xdf = xdfA.absolutePath), null, null)

            fixture.controller.openCar(carA.id)
            val (scopeA, sessionA) = MxTKoin.openCarScope(fixture.koin, CarContext.forCar(carA), keyPrefix = "carA")
            try {
                val pinnedCal = assertIs<PinnedCalibrationRepositoryView>(sessionA.calibration)
                val pinnedSettings = assertIs<StoreCarSettingsRepository>(sessionA.settings)
                val pinnedWorkspace = assertIs<StoreProjectWorkspaceRepository>(sessionA.workspace)

                val tablePairA = sessionA.calibration.state.value.tables.single()
                val defA = tablePairA.first
                assertEquals(11.0, tablePairA.second.zAxis[0][0], 1e-6)
                sessionA.settings.saveKfmiopSettings(KfmiopSettings(maxMapPressure = 2900.0, maxBoostPressure = 1900.0))
                sessionA.workspace.setLogHeader(Me7LogFileContract.Header.RPM_COLUMN_HEADER, "rpm_car_a")

                // Switch active car to Car B while Car A's CarScope is still open (teardown window).
                fixture.controller.openCar(carB.id)

                // Car A's pinned session MUST NOT expose Car B's tables, settings, or headers!
                assertTrue(sessionA.calibration.state.value.tables.isEmpty(), "Pinned Car A view must drop Car B's tables")
                assertEquals(2900.0, sessionA.settings.kfmiopSettings.value.maxMapPressure, 1e-6)
                assertEquals("rpm_car_a", sessionA.workspace.state.value.logHeaders[Me7LogFileContract.Header.RPM_COLUMN_HEADER])

                // Late writes across ALL pinned repositories (settings, workspace, calibration slots & KFZW switch maps)
                // must target Car A and NEVER leak into Car B!
                sessionA.settings.saveKfmiopSettings(KfmiopSettings(maxMapPressure = 3100.0, maxBoostPressure = 2100.0))
                sessionA.workspace.setLogHeader(Me7LogFileContract.Header.RPM_COLUMN_HEADER, "rpm_car_a_late")
                pinnedCal.selectMap(CalibrationMapSlot.KFMIOP, defA)
                pinnedCal.selectMapByStorageKey(CalibrationMapSlot.KFMIRL.storageKey, defA)
                pinnedCal.addKfzwSwitchMap(defA)
                assertEquals(1, pinnedCal.kfzwSwitchMapCount())
                assertEquals(1, pinnedCal.kfzwSwitchMaps().size)
                pinnedCal.removeKfzwSwitchMap(0)
                assertEquals(0, pinnedCal.kfzwSwitchMapCount())
                pinnedCal.replaceAllKfzwSwitchMaps(listOf(defA))
                assertEquals(1, pinnedCal.kfzwSwitchMapCount())
                assertTrue(CalibrationMapSlot.KFMIOP.storageKey in pinnedCal.selectedMapAssignments())
                assertNotNull(pinnedCal.findMapByStorageKey(CalibrationMapSlot.KFMIOP.storageKey, listOf(tablePairA)))
                assertNull(pinnedCal.findMap(CalibrationMapSlot.KFMIOP), "State tables are empty when Car B is open")
                assertEquals(11.0, pinnedCal.readTablesFromBin(binA, listOf(defA)).getOrThrow().single().second.zAxis[0][0], 1e-6)
                assertNotNull(pinnedCal.findRevisionBin(carA.id, 0))

                val storedCarB = fixture.store.cars.value.first { it.id == carB.id }
                val storedCarA = fixture.store.cars.value.first { it.id == carA.id }
                assertEquals(3100.0, storedCarA.setup.settings?.kfmiop?.maxMapPressure)
                assertEquals("rpm_car_a_late", storedCarA.setup.settings?.logHeaders?.get(Me7LogFileContract.Header.RPM_COLUMN_HEADER.name))
                assertTrue(CalibrationMapSlot.KFMIOP.storageKey in storedCarA.setup.maps)
                assertEquals(1, storedCarA.setup.kfzwSwitchMaps.size)

                assertFalse(storedCarB.setup.settings?.kfmiop?.maxMapPressure == 3100.0, "Car A settings write leaked into Car B!")
                assertNull(storedCarB.setup.settings?.logHeaders?.get(Me7LogFileContract.Header.RPM_COLUMN_HEADER.name), "Car A header write leaked into Car B!")
                assertTrue(storedCarB.setup.maps.isEmpty(), "Car A calibration map assignment leaked into Car B!")
                assertTrue(storedCarB.setup.kfzwSwitchMaps.isEmpty(), "Car A KFZW switch write leaked into Car B!")

                // Closing Car A's scope must close PinnedCalibrationRepositoryView AND cancel pinned collectors.
                scopeA.close()
                assertTrue(pinnedCal.isClosed)
                // Switching back to Car A must NOT repopulate the closed calibration/workspace/settings views!
                fixture.controller.openCar(carA.id)
                assertTrue(pinnedCal.state.value.tables.isEmpty(), "Closed PinnedCalibrationRepositoryView must not resume collecting")
                fixture.store.updateCar(carA.id) { c ->
                    val base = c.setup.settings ?: data.profile.ConfigurationProfile()
                    c.copy(
                        setup = c.setup.copy(
                            settings = base.copy(
                                logHeaders = base.logHeaders + (Me7LogFileContract.Header.RPM_COLUMN_HEADER.name to "after_close")
                            )
                        )
                    )
                }
                assertEquals(
                    "rpm_car_a_late",
                    pinnedWorkspace.state.value.logHeaders[Me7LogFileContract.Header.RPM_COLUMN_HEADER],
                    "Closed StoreProjectWorkspaceRepository must stop collecting"
                )
                assertTrue(pinnedSettings.isCarPinned)

                // Verify Koin's own onClose handlers fire on a raw createScope<CarScopeOwner>() without openCarScope's ScopeCallback.
                val rawScope = fixture.koin.createScope<CarScopeOwner>("raw-onclose-check")
                val ctxA = CarContext.forCar(carA)
                val rawCal = assertIs<PinnedCalibrationRepositoryView>(rawScope.get<CalibrationRepository> { parametersOf(ctxA) })
                val rawWs = assertIs<StoreProjectWorkspaceRepository>(rawScope.get<ProjectWorkspaceRepository> { parametersOf(ctxA) })
                assertIs<StoreCarSettingsRepository>(rawScope.get<CarSettingsRepository> { parametersOf(ctxA) })
                rawScope.close()
                assertTrue(rawCal.isClosed, "Koin onClose must close PinnedCalibrationRepositoryView")
                fixture.store.updateCar(carA.id) { c ->
                    val base = c.setup.settings ?: data.profile.ConfigurationProfile()
                    c.copy(
                        setup = c.setup.copy(
                            settings = base.copy(
                                logHeaders = base.logHeaders + (Me7LogFileContract.Header.RPM_COLUMN_HEADER.name to "after_raw_close")
                            )
                        )
                    )
                }
                assertEquals(
                    "after_close",
                    rawWs.state.value.logHeaders[Me7LogFileContract.Header.RPM_COLUMN_HEADER],
                    "Koin onClose must close pinned StoreProjectWorkspaceRepository"
                )
            } finally {
                if (!scopeA.closed) scopeA.close()
            }
        }
    }

    @Test
    fun `OptimizerViewModel routes XDF patch and HTML report export through CalibrationExportGateway`(@TempDir dir: File) =
        runTest {
            val testDispatcher = StandardTestDispatcher(testScheduler)
            val dispatchers = object : DispatcherProvider {
                override val main: CoroutineDispatcher = testDispatcher
                override val io: CoroutineDispatcher = testDispatcher
                override val default: CoroutineDispatcher = testDispatcher
            }
            val fakeExporter = FakeCalibrationExportGateway()
            val fakeCalibration = FakeCalibrationRepository()
            val fakeLogs = FakeLogSessionRepository()
            val kfldrlDef = fakeTableDef("KFLDRL", rows = 2, cols = 2)
            val kfldimxDef = fakeTableDef("KFLDIMX", rows = 2, cols = 2)
            val map2x2 = domain.math.map.Map3d(
                arrayOf(300.0, 600.0),
                arrayOf(3000.0, 5000.0),
                arrayOf(arrayOf(20.0, 40.0), arrayOf(30.0, 50.0)),
            )
            val binA = File(dir, "551M.bin").apply { writeBytes(ByteArray(32)) }
            fakeCalibration.updateState {
                it.copy(
                    tables = listOf(kfldrlDef to map2x2, kfldimxDef to map2x2),
                    tableDefinitions = listOf(kfldrlDef, kfldimxDef),
                    binFile = binA,
                    mapSource = binA,
                )
            }
            fakeCalibration.assignSlot(CalibrationMapSlot.KFLDRL, kfldrlDef to map2x2)
            fakeCalibration.assignSlot(CalibrationMapSlot.KFLDIMX, kfldimxDef to map2x2)

            val fakeLog = File(dir, "pull.csv").apply {
                writeText(
                    buildString {
                        appendLine("TIME,nmot,wdkba,ldtvm,pus_w,pvdks_w,pssol_w,rlsol_w,rl_w")
                        repeat(15) { i ->
                            appendLine("${i * 0.05},${3000 + i * 100},95.0,45.0,1000.0,1550.0,1600.0,150.0,145.0")
                        }
                    }
                )
            }
            val parsedMe7 = data.parser.me7log.Me7LogParser().parseLogFile(
                data.parser.me7log.Me7LogParser.LogType.OPTIMIZER,
                fakeLog,
            )
            fakeLogs.nextOptimizerLogs = ecu.api.EcuLogAdapter.ParsedOptimizerLogs(me7FormatValues = parsedMe7)
            fakeLogs.nextLdrpidLogs = ecu.api.EcuLogAdapter.ParsedLdrpidLogs(me7FormatValues = parsedMe7)

            val app = MxTKoin.createApplication(
                listOf(
                    fakeMxTModule(
                        dispatchers = dispatchers,
                        calibration = fakeCalibration,
                        exporter = fakeExporter,
                        logsFactory = { fakeLogs },
                    )
                )
            )
            val carContext = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(app.koin, carContext, keyPrefix = "opt-export")
            val vm = scope.get<OptimizerViewModel> { parametersOf(carContext) }
            try {
                vm.onKfldimxFromSteadyDutyChanged(true)
                vm.onToolLogsChanged(OptimizerToolLogsInput("sig-1", listOf(fakeLog), "Rev. 0"))
                testScheduler.advanceUntilIdle()
                val result = assertNotNull(vm.uiState.value.result, "OptimizerViewModel did not produce a result")

                val xdfOut = File(dir, "patch.xdf")
                val htmlOut = File(dir, "report.html")
                vm.exportXdfPatch(xdfOut)
                assertTrue(vm.uiState.value.exportStatus.startsWith("OK: XDF patch exported"), vm.uiState.value.exportStatus)
                assertEquals(1, fakeExporter.writtenXdfPatches.size)
                val (writtenFile, writtenCorrections) = fakeExporter.writtenXdfPatches.single()
                assertEquals(xdfOut, writtenFile)
                assertTrue(writtenCorrections.isNotEmpty(), "exportXdfPatch must pass computed corrections, not emptyList()")
                assertTrue(
                    writtenCorrections.any { (def, _) -> def.tableName == "KFLDRL" || def.tableName == "KFLDIMX" },
                    "Expected KFLDRL or KFLDIMX delta in exported corrections: ${writtenCorrections.map { it.first.tableName }}"
                )

                vm.exportHtmlReport(htmlOut)
                assertEquals("OK: HTML report exported", vm.uiState.value.exportStatus)
                assertEquals(1, fakeExporter.exportedReports.size)
                assertEquals(htmlOut, fakeExporter.exportedReports.single().first)
                assertSame(result, fakeExporter.exportedReports.single().second)

                // Error path propagation for both export operations.
                fakeExporter.nextError = IllegalStateException("disk full")
                vm.exportXdfPatch(xdfOut)
                assertTrue("disk full" in vm.uiState.value.exportStatus, vm.uiState.value.exportStatus)
                vm.exportHtmlReport(htmlOut)
                assertTrue("disk full" in vm.uiState.value.exportStatus, vm.uiState.value.exportStatus)
            } finally {
                vm.close()
                scope.close()
                app.close()
            }
        }
}
