package di

import AppShutdownCoordinator
import androidx.compose.ui.test.ExperimentalTestApi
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
import data.project.draft.DraftCar
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.port.BinWriteOutcome
import domain.port.CalibrationState
import domain.port.DispatcherProvider
import domain.port.RecordingCoordinator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import support.TestCarFixture
import support.runComposeUiTest
import ui.screens.configuration.ConfigurationViewModel
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

/**
 * Red-before-green TDD tests for concrete defects found in Step 5 adversarial review:
 * 1. Pinned [data.repository.StoreProjectWorkspaceRepository] mutating/exporting the newly-opened car.
 * 2. [data.repository.PinnedCalibrationRepositoryView] leaking transient Car B emissions to Car A collectors.
 * 3. [rememberCarScopedViewModel] omitting `carContext.carId` from `remember` keys.
 * 4. Retained Car A `CarSession.binWriter` writing into Car B's open draft after car switch.
 * 5. [RecordingCoordinator] QUIT deduplication gap before main `action()` + mid-disconnect recording loss + main thread confinement.
 */
@OptIn(ExperimentalTestApi::class)
class AdversarialReviewStep5TddTest {

    private fun writeSimpleXdf(file: File, title: String = "KFMIOP"): File = file.apply {
        writeText(
            """
            <XDFFORMAT version="1.60"><XDFTABLE uniqueid="0x1"><title>$title</title><description>Desc</description>
            <XDFAXIS id="x" uniqueid="0x0"><EMBEDDEDDATA mmedaddress="0x08" mmedelementsizebits="8" mmedcolcount="2"/><indexcount>2</indexcount><units>%</units><MATH equation="X"><VAR id="X"/></MATH></XDFAXIS>
            <XDFAXIS id="y" uniqueid="0x0"><EMBEDDEDDATA mmedaddress="0x04" mmedelementsizebits="8" mmedrowcount="2"/><indexcount>2</indexcount><units>rpm</units><MATH equation="X"><VAR id="X"/></MATH></XDFAXIS>
            <XDFAXIS id="z"><EMBEDDEDDATA mmedaddress="0x10" mmedelementsizebits="8" mmedrowcount="2" mmedcolcount="2"/><units>%</units><MATH equation="X"><VAR id="X"/></MATH></XDFAXIS>
            </XDFTABLE></XDFFORMAT>
            """.trimIndent()
        )
    }

    @Test
    fun `pinned StoreProjectWorkspaceRepository mutations and profile export target pinned car without corrupting newly opened car`(
        @TempDir dir: File,
    ) {
        val xdfA = writeSimpleXdf(File(dir, "a.xdf"))
        val xdfA2 = writeSimpleXdf(File(dir, "a2.xdf"))
        val xdfB = writeSimpleXdf(File(dir, "b.xdf"))
        val binA = File(dir, "a.bin").apply { writeBytes(ByteArray(64) { 11 }) }
        val binA2 = File(dir, "a2.bin").apply { writeBytes(ByteArray(64) { 12 }) }
        val binB = File(dir, "b.bin").apply { writeBytes(ByteArray(64) { 22 }) }

        TestCarFixture.unconfined(root = File(dir, "store")).use { fixture ->
            val customer = fixture.ensureCustomer("You")
            val carA = fixture.store.createCar(customer.id, "Car A", EcuPlatform.ME7, binA, CarDefinitions(xdf = xdfA.absolutePath), null, null)
            val carB = fixture.store.createCar(customer.id, "Car B", EcuPlatform.ME7, binB, CarDefinitions(xdf = xdfB.absolutePath), null, null)
            fixture.store.setVin(carB.id, "WAUZZZ8D01B000002")

            fixture.controller.openCar(carA.id)
            val (scopeA, sessionA) = MxTKoin.openCarScope(fixture.koin, CarContext.forCar(carA), keyPrefix = "ws-pin-a")
            try {
                sessionA.workspace.setLogHeader(Me7LogFileContract.Header.RPM_COLUMN_HEADER, "rpm_a_custom")

                // Switch active car to Car B while Car A's scope is still alive.
                fixture.controller.openCar(carB.id)

                // Late mutations through Car A's pinned workspace MUST target Car A, never Car B.
                sessionA.workspace.setVin("WAUZZZ8D01A000001")
                sessionA.workspace.setHack5120(true)
                sessionA.workspace.selectBinFile(binA2)
                sessionA.workspace.selectXdfFile(xdfA2)
                val exportedA = sessionA.workspace.exportCurrentProfile("Exported A")

                val storedA = fixture.store.cars.value.first { it.id == carA.id }
                val storedB = fixture.store.cars.value.first { it.id == carB.id }

                // Car B must remain completely unmodified.
                assertEquals("WAUZZZ8D01B000002", storedB.vin, "Car A workspace.setVin corrupted Car B!")
                assertFalse(storedB.hack5120, "Car A workspace.setHack5120 corrupted Car B!")
                assertEquals(binB.canonicalPath, File(storedB.workingBin!!).canonicalPath, "Car A workspace.selectBinFile corrupted Car B!")
                assertEquals(xdfB.canonicalPath, File(storedB.definitions.xdf!!).canonicalPath, "Car A workspace.selectXdfFile corrupted Car B!")

                // Car A must receive its own mutations and export its own headers.
                assertEquals("WAUZZZ8D01A000001", storedA.vin)
                assertTrue(storedA.hack5120)
                assertEquals(binA2.canonicalPath, File(storedA.workingBin!!).canonicalPath)
                assertEquals(xdfA2.canonicalPath, File(storedA.definitions.xdf!!).canonicalPath)
                assertEquals("rpm_a_custom", exportedA.logHeaders[Me7LogFileContract.Header.RPM_COLUMN_HEADER.name])
            } finally {
                if (!scopeA.closed) scopeA.close()
            }
        }
    }

    @Test
    fun `PinnedCalibrationRepositoryView emits zero transient Car B snapshots to Car A collectors on car switch`(
        @TempDir dir: File,
    ) = runBlocking {
        val xdf = writeSimpleXdf(File(dir, "m.xdf"))
        val binA = File(dir, "a.bin").apply { writeBytes(ByteArray(64) { 11 }) }
        val binB = File(dir, "b.bin").apply { writeBytes(ByteArray(64) { 22 }) }

        TestCarFixture.unconfined(root = File(dir, "store")).use { fixture ->
            val customer = fixture.ensureCustomer("You")
            val carA = fixture.store.createCar(customer.id, "Car A", EcuPlatform.ME7, binA, CarDefinitions(xdf = xdf.absolutePath), null, null)
            val carB = fixture.store.createCar(customer.id, "Car B", EcuPlatform.ME7, binB, CarDefinitions(xdf = xdf.absolutePath), null, null)

            fixture.controller.openCar(carA.id)
            val (scopeA, sessionA) = MxTKoin.openCarScope(fixture.koin, CarContext.forCar(carA), keyPrefix = "glitch-a")
            val observed = CopyOnWriteArrayList<CalibrationState>()
            val collectorJob = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                sessionA.calibration.state.collect { observed.add(it) }
            }
            try {
                assertEquals(11.0, sessionA.calibration.state.value.tables.single().second.zAxis[0][0], 1e-6)
                observed.clear()

                // Switching to Car B must NEVER transiently emit Car B's binFile, mapSource, or tables to Car A!
                fixture.controller.openCar(carB.id)

                val leaked = observed.filter { st ->
                    st.binFile?.canonicalPath == binB.canonicalPath ||
                        st.mapSource?.canonicalPath == binB.canonicalPath ||
                        st.tables.any { (_, m) -> m.zAxis[0][0] == 22.0 }
                }
                assertTrue(
                    leaked.isEmpty(),
                    "PinnedCalibrationRepositoryView leaked ${leaked.size} transient Car B snapshot(s) to Car A: $leaked"
                )
                assertTrue(sessionA.calibration.state.value.tables.isEmpty())
            } finally {
                collectorJob.cancel()
                if (!scopeA.closed) scopeA.close()
            }
        }
    }

    @Test
    fun `rememberCarScopedViewModel recreates standalone car scope when switching between two cars of same platform and hack5120`(
        @TempDir dir: File,
    ) = runComposeUiTest {
        val xdf = writeSimpleXdf(File(dir, "m.xdf"))
        val binA = File(dir, "car_a.bin").apply { writeBytes(ByteArray(64) { 11 }) }
        val binB = File(dir, "car_b.bin").apply { writeBytes(ByteArray(64) { 22 }) }

        TestCarFixture.unconfined(root = File(dir, "store")).use { fixture ->
            val customer = fixture.ensureCustomer("You")
            val carA = fixture.store.createCar(customer.id, "Car A", EcuPlatform.ME7, binA, CarDefinitions(xdf = xdf.absolutePath), null, null)
            val carB = fixture.store.createCar(customer.id, "Car B", EcuPlatform.ME7, binB, CarDefinitions(xdf = xdf.absolutePath), null, null)
            fixture.controller.openCar(carA.id)

            val activeVm = AtomicReference<ConfigurationViewModel>()
            setContent {
                // Standalone composition without ProvideCarScope — exercises rememberCarScopedViewModel's ownedScope keys.
                fixture.ProvideKoin {
                    activeVm.set(rememberConfigurationViewModel())
                }
            }
            waitForIdle()
            val vmA = activeVm.get()
            assertEquals("car_a.bin", vmA.uiState.value.binFile.name)

            // Same-car mutation (VIN update) MUST keep the standalone ViewModel alive instead of recreating it!
            fixture.store.setVin(carA.id, "WAUZZZ8D01A999999")
            waitForIdle()
            assertEquals(vmA, activeVm.get(), "Same-car store mutation must not destroy standalone ViewModel")

            // Switch to Car B (same ME7 platform and hack5120 = false).
            fixture.controller.openCar(carB.id)
            waitForIdle()

            val vmB = activeVm.get()
            assertNotSame(vmA, vmB, "Standalone ViewModel must re-scope when carId changes even if platform and hack5120 match")
            assertEquals("car_b.bin", vmB.uiState.value.binFile.name)
            assertEquals(1, vmB.uiState.value.tableDefinitions.size)
        }
    }

    @Test
    fun `pinned CarScope BinWriteGateway refuses writes after active car switches and never mutates another car draft`(
        @TempDir dir: File,
    ) {
        val xdf = writeSimpleXdf(File(dir, "m.xdf"))
        val binA = File(dir, "a.bin").apply { writeBytes(ByteArray(64) { 11 }) }
        val binB = File(dir, "b.bin").apply { writeBytes(ByteArray(64) { 22 }) }

        TestCarFixture.unconfined(root = File(dir, "store")).use { fixture ->
            val customer = fixture.ensureCustomer("You")
            val carA = fixture.store.createCar(customer.id, "Car A", EcuPlatform.ME7, binA, CarDefinitions(xdf = xdf.absolutePath), null, null)
            val carB = fixture.store.createCar(customer.id, "Car B", EcuPlatform.ME7, binB, CarDefinitions(xdf = xdf.absolutePath), null, null)

            fixture.controller.openCar(carA.id)
            fixture.controller.draftService.create(DraftCar(carA.id, fixture.controller.carDir(carA.id)), fromParent = 0)
            val (scopeA, sessionA) = MxTKoin.openCarScope(fixture.koin, CarContext.forCar(carA), keyPrefix = "bin-pin-a")
            try {
                val defA = sessionA.calibration.state.value.tables.single().first
                val newMap = Map3d(arrayOf(1.0, 2.0), arrayOf(1.0, 2.0), arrayOf(arrayOf(99.0, 99.0), arrayOf(99.0, 99.0)))

                // Verify PinnedBinWriteGateway forwards WriteCommitObservable listeners to delegate.
                val commitObservable = assertIs<data.adapter.WriteCommitObservable>(sessionA.binWriter)
                assertTrue(commitObservable.writeCommitListenerCount() >= 1, "CarSharedAxisWorkspace listener must register through PinnedBinWriteGateway")

                // Switch to Car B BEFORE creating draftB: delegate now reports Car B's "Create a draft..." refusal,
                // which PinnedBinWriteGateway.filterTarget MUST replace with "Active car changed..." (kills openCarId != carId mutant).
                fixture.controller.openCar(carB.id)
                val refusedBeforeDraft = assertIs<WriteTarget.Refused>(sessionA.binWriter.resolveWriteTarget())
                assertTrue(
                    "Active car changed" in refusedBeforeDraft.reason,
                    "Expected inactive-car refusal reason before draftB exists, got: ${refusedBeforeDraft.reason}"
                )
                val flowBeforeDraft = assertIs<WriteTarget.Refused>(sessionA.binWriter.writeTargetFlow.value)
                assertTrue(
                    "Active car changed" in flowBeforeDraft.reason,
                    "Expected inactive-car refusal on writeTargetFlow, got: ${flowBeforeDraft.reason}"
                )

                val draftB = fixture.controller.draftService.create(DraftCar(carB.id, fixture.controller.carDir(carB.id)), fromParent = 0)
                val bytesBefore = draftB.binFile.readBytes()

                // Stale Car A gateway MUST refuse writeTargetFlow, resolveWriteTarget, writeToDraft, and writeBatchToFile!
                assertIs<WriteTarget.Refused>(sessionA.binWriter.writeTargetFlow.value)
                assertIs<WriteTarget.Refused>(sessionA.binWriter.resolveWriteTarget())
                val outcome = sessionA.binWriter.writeToDraft(defA, newMap)
                assertIs<BinWriteOutcome.Error>(outcome, "Stale Car A binWriter must refuse write after switch to Car B")
                val fileWriteErr = runCatching {
                    sessionA.binWriter.writeBatchToFile(draftB.binFile, listOf(defA to newMap))
                }.exceptionOrNull()
                assertIs<IllegalStateException>(fileWriteErr, "Stale Car A binWriter must refuse writeBatchToFile after switch")
                assertTrue(bytesBefore.contentEquals(draftB.binFile.readBytes()), "Car A binWriter mutated Car B's draft BIN!")
            } finally {
                if (!scopeA.closed) scopeA.close()
            }
        }
    }

    private class ControllableLogger(initialStatus: LoggerStatus = LoggerStatus.CONNECTED) : LoggerManager {
        val disconnectEntered = CountDownLatch(1)
        val allowDisconnect = CompletableDeferred<Unit>()
        val stopLoggingCalls = AtomicInteger(0)
        val disconnectCalls = AtomicInteger(0)

        private val _status = MutableStateFlow(initialStatus)
        override val status: StateFlow<LoggerStatus> = _status
        private val _statusMessage = MutableStateFlow("")
        override val statusMessage: StateFlow<String> = _statusMessage
        private val _samples = MutableSharedFlow<LogSample>(extraBufferCapacity = 4)
        override val samples: SharedFlow<LogSample> = _samples
        private val _variables = MutableStateFlow<List<LogVariable>>(emptyList())
        override val variables: StateFlow<List<LogVariable>> = _variables
        private val _session = MutableStateFlow<LogSession?>(null)
        override val session: StateFlow<LogSession?> = _session

        fun beginRecordingWithSample() {
            val v = LogVariable("nmot", "nmot", "rpm", 0)
            _variables.value = listOf(v)
            _session.value = LogSession(
                variables = listOf(v),
                samples = mutableListOf(LogSample(0.0, doubleArrayOf(3000.0))),
                startTime = 1000L,
            )
            _status.value = LoggerStatus.LOGGING
        }

        override suspend fun connect(config: LoggerConfig) = Unit
        override suspend fun startLogging() {
            beginRecordingWithSample()
        }
        override suspend fun stopLogging() {
            stopLoggingCalls.incrementAndGet()
            _status.value = LoggerStatus.CONNECTED
        }
        override suspend fun disconnect() {
            disconnectCalls.incrementAndGet()
            disconnectEntered.countDown()
            allowDisconnect.await()
            _status.value = LoggerStatus.DISCONNECTED
        }
    }

    @Test
    fun `RecordingCoordinator holds quitInProgress until main action runs, confines callbacks to main thread, and saves recordings started mid-disconnect`(
        @TempDir dir: File,
    ) {
        val mainExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-main-edt") }
        val bgExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-bg-worker") }
        val dispatchers = object : DispatcherProvider {
            override val main: CoroutineDispatcher = mainExecutor.asCoroutineDispatcher()
            override val io: CoroutineDispatcher = bgExecutor.asCoroutineDispatcher()
            override val default: CoroutineDispatcher = bgExecutor.asCoroutineDispatcher()
        }
        val savedRecordings = AtomicInteger(0)
        val logsRepo = object : domain.port.CarLogLibraryRepository by FakeCarLogLibraryRepository() {
            override fun saveRecording(
                car: data.project.Car,
                revision: Int,
                session: LogSession,
                fileName: String,
            ): data.logs.ImportResult {
                savedRecordings.incrementAndGet()
                val out = File(dir, fileName).apply { writeText("TIME,nmot\n0.0,3000\n") }
                return data.logs.ImportResult.Imported(
                    fileName = fileName,
                    log = data.logs.StoredLog(
                        carId = car.id,
                        revision = revision,
                        file = out,
                        origin = data.logs.LogOrigin.RECORDED,
                        originalName = fileName,
                        addedAt = "2026-01-01T00:00:00Z",
                        sha256 = "0000",
                        facts = data.logs.LogFacts(kind = data.logs.LogKind.MXT_LOGGER_CSV),
                    ),
                )
            }
        }
        val coordinator = RecordingCoordinator(
            projects = FakeAppProjectRepository(),
            logs = logsRepo,
            dispatchers = dispatchers,
        )
        try {
            val logger1 = ControllableLogger()
            val logger2 = ControllableLogger()
            logger2.allowDisconnect.complete(Unit)
            val car1 = data.project.Car(id = "car-1", customerId = "cust-1", name = "Car 1", family = EcuPlatform.ME7, createdAt = "2026-01-01T00:00:00Z")
            val car2 = data.project.Car(id = "car-2", customerId = "cust-1", name = "Car 2", family = EcuPlatform.ME7, createdAt = "2026-01-01T00:00:00Z")

            // Direct check: disconnectAll(skipBusy = true) must skip a busy watched logger instead of disconnecting it.
            val busyOnlyLogger = ControllableLogger()
            busyOnlyLogger.allowDisconnect.complete(Unit)
            coordinator.watch(busyOnlyLogger, car = car2)
            busyOnlyLogger.beginRecordingWithSample()
            runBlocking { coordinator.disconnectAll(skipBusy = true) }
            assertEquals(0, busyOnlyLogger.disconnectCalls.get(), "disconnectAll(skipBusy = true) must not disconnect a recording logger")
            coordinator.reset()

            coordinator.getOrCreateLogger("car-1") { logger1 }
            coordinator.getOrCreateLogger("car-2") { logger2 }
            // Watch logger1 FIRST so disconnectAll(skipBusy = true) blocks on logger1 before inspecting logger2!
            coordinator.watch(logger1, car = car1)
            coordinator.watch(logger2, car = car2)

            // Block the main thread briefly AFTER disconnect finishes so we can test a second QUIT arriving
            // between disconnectAll() completion and action() execution on main!
            val blockMainEntered = CountDownLatch(1)
            val releaseMain = CountDownLatch(1)
            val quitThread = AtomicReference<String>()
            val quitCalls = AtomicInteger(0)
            val quitFinished = CountDownLatch(1)

            coordinator.request(RecordingCoordinator.Reason.QUIT) {
                quitThread.set(Thread.currentThread().name)
                quitCalls.incrementAndGet()
                quitFinished.countDown()
            }

            assertTrue(logger1.disconnectEntered.await(5, TimeUnit.SECONDS))
            // Simulate user starting a recording on logger2 while logger1 is still disconnecting!
            logger2.beginRecordingWithSample()

            // Hold main thread so action() is queued after disconnectAll() finishes.
            mainExecutor.execute {
                blockMainEntered.countDown()
                releaseMain.await(5, TimeUnit.SECONDS)
            }
            assertTrue(blockMainEntered.await(5, TimeUnit.SECONDS))
            logger1.allowDisconnect.complete(Unit)

            // Give bg worker time to finish disconnectAll() and enqueue action() on the blocked main thread.
            Thread.sleep(150)

            // A second QUIT arriving right now MUST still be deduplicated because quitInProgress stays true until action() runs!
            val duplicateFired = AtomicBoolean(false)
            coordinator.request(RecordingCoordinator.Reason.QUIT) {
                duplicateFired.set(true)
                quitCalls.incrementAndGet()
            }

            releaseMain.countDown()
            assertTrue(quitFinished.await(5, TimeUnit.SECONDS), "Quit action never ran on main thread")
            // Drain main executor to be certain no duplicate callback was enqueued.
            val drain = CountDownLatch(1)
            mainExecutor.execute { drain.countDown() }
            assertTrue(drain.await(5, TimeUnit.SECONDS))

            assertTrue(
                quitThread.get()?.startsWith("test-main-edt") == true,
                "QUIT action must execute on dispatchers.main, got ${quitThread.get()}"
            )
            assertFalse(duplicateFired.get(), "Duplicate QUIT arriving before main action ran must be deduplicated")
            assertEquals(1, quitCalls.get(), "QUIT action must fire exactly once")
            assertTrue(
                logger2.stopLoggingCalls.get() >= 1,
                "Recording started on logger2 mid-disconnect must be stopped and saved before quit action fires"
            )
            assertEquals(1, savedRecordings.get(), "Recording started mid-disconnect must be persisted before quit")

            // Verify leave(pending) also confines pending.action() to dispatchers.main.
            val leaveThread = AtomicReference<String>()
            val leaveDone = CountDownLatch(1)
            runBlocking {
                coordinator.leave(
                    RecordingCoordinator.Pending(RecordingCoordinator.Reason.QUIT) {
                        leaveThread.set(Thread.currentThread().name)
                        leaveDone.countDown()
                    }
                )
            }
            assertTrue(leaveDone.await(5, TimeUnit.SECONDS))
            assertTrue(
                leaveThread.get()?.startsWith("test-main-edt") == true,
                "leave(pending) action must execute on dispatchers.main, got ${leaveThread.get()}"
            )
        } finally {
            coordinator.close()
            mainExecutor.shutdownNow()
            bgExecutor.shutdownNow()
        }
    }

    @Test
    fun `AppShutdownCoordinator deduplicates UI exit, runs flush and close off-main after UI exits, and tolerates repeated calls`() =
        runBlocking {
            val mainExec = Executors.newSingleThreadExecutor { r -> Thread(r, "shutdown-main") }
            val ioExec = Executors.newSingleThreadExecutor { r -> Thread(r, "shutdown-io") }
            val dispatchers = object : DispatcherProvider {
                override val main: CoroutineDispatcher = mainExec.asCoroutineDispatcher()
                override val io: CoroutineDispatcher = ioExec.asCoroutineDispatcher()
                override val default: CoroutineDispatcher = ioExec.asCoroutineDispatcher()
            }
            val events = CopyOnWriteArrayList<String>()
            val flushThread = AtomicReference<String>()
            val closeThread = AtomicReference<String>()
            val uiExits = AtomicInteger(0)
            val coordinator = AppShutdownCoordinator(
                dispatchers = dispatchers,
                flushOnExit = {
                    flushThread.set(Thread.currentThread().name)
                    events.add("flush")
                },
                closeKoin = {
                    closeThread.set(Thread.currentThread().name)
                    events.add("close")
                },
            )
            try {
                // Concurrent UI exit requests deduplicate to one exitApplication call, without closing Koin yet.
                coordinator.requestUiExit {
                    uiExits.incrementAndGet()
                    events.add("ui-exit")
                }
                coordinator.requestUiExit {
                    uiExits.incrementAndGet()
                    events.add("ui-exit-dup")
                }
                assertEquals(1, uiExits.get())
                assertEquals(listOf("ui-exit"), events.toList(), "Koin must stay open until UI exit completes")

                // Off-main teardown runs flush -> close strictly on dispatchers.io and deduplicates.
                coordinator.completeOffMain()
                coordinator.completeOffMain()
                assertEquals(listOf("ui-exit", "flush", "close"), events.toList())
                assertTrue(flushThread.get()?.startsWith("shutdown-io") == true, "flushOnExit ran on ${flushThread.get()}")
                assertTrue(closeThread.get()?.startsWith("shutdown-io") == true, "closeKoin ran on ${closeThread.get()}")
            } finally {
                mainExec.shutdownNow()
                ioExec.shutdownNow()
            }
        }
}
