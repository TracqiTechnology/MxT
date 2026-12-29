package di

import data.contract.Me7LogFileContract
import data.model.EcuPlatform
import data.project.CarContext
import data.project.draft.Draft
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.me7.Me7ProtectionMaps.Me7MapSpec
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import domain.port.ParsedWdkugdnLogs
import domain.port.WdkugdnCamLog
import domain.port.WdkugdnCamSample
import ecu.api.EcuLogAdapter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import ui.screens.ldrpid.LDRPID_NOTHING_TO_WRITE
import ui.screens.ldrpid.LdrpidViewModel
import ui.screens.me7maps.LimitMapsGroup
import ui.screens.me7maps.Me7ProtectionPendingWrite
import ui.screens.me7maps.Me7ProtectionViewModel
import ui.screens.wdkugdn.WdkugdnViewModel
import java.io.File
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pure fake-backed ViewModel tests for Wave 4A ([Me7ProtectionViewModel], [WdkugdnViewModel],
 * and [LdrpidViewModel]), verifying all 16/16 calibration screens operate strictly through
 * Koin-injected domain ports with synchronous BIN re-read projection and CarScope cancellation.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Wave4AViewModelTest {

    // ── Me7ProtectionViewModel ────────────────────────────────────────────

    @Test
    fun `Me7ProtectionViewModel computes 5120 MAP sensor wizard, writes DSLGRAD and DSLOFS atomically, and scales LDRQ0DY`(
        @TempDir tmp: File
    ) = runTest {
        val bin = File(tmp, "s4.bin").apply { writeBytes(ByteArray(64)) }
        val dslgradDef = fakeTableDef("DSLGRAD", "DSLGRAD slope", "hPa/V", rows = 1, cols = 1, zAddress = 0x100)
        val dslofsDef = fakeTableDef("DSLOFS", "DSLOFS offset", "hPa", rows = 1, cols = 1, zAddress = 0x102)
        val q0Def = fakeTableDef("LDRQ0DY", "Q0 gain", "%", rows = 1, cols = 4, zAddress = 0x200)
        val dslgrad = dslgradDef to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(500.0)))
        val dslofs = dslofsDef to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(100.0)))
        val q0 = q0Def to Map3d(arrayOf(2000.0, 3000.0, 4500.0, 6000.0), emptyArray(), arrayOf(arrayOf(150.0, 170.0, 175.0, 160.0)))

        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = listOf(dslgrad, dslofs, q0),
                tableDefinitions = listOf(dslgradDef, dslofsDef, q0Def),
                binFile = bin,
                mapSource = bin
            )
        )
        val writer = FakeBinWriteGateway(
            WriteTarget.ToDraft(Draft(carId = "s4", number = 1, parent = 0, binFile = bin, createdAt = Instant.EPOCH))
        ).apply {
            encodableRangeResolver = { 0.0..300.0 }
        }
        val settings = FakeCarSettingsRepository(initialHack5120 = false)

        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, writer, settings))
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "me7-prot")
            val vm = scope.get<Me7ProtectionViewModel> { parametersOf(ctx) }

            // A resolved 5120 BIN halves the ECU slope and offset.
            val nativeSlope = vm.uiState.value.calcResult!!.ecuDslgradHpaPerV
            settings.setHack5120(true)
            assertTrue(settings.hack5120.value)
            assertTrue(vm.uiState.value.hack5120)
            assertEquals(nativeSlope * 0.5, vm.uiState.value.calcResult!!.ecuDslgradHpaPerV, 1e-6)

            // Write DSLGRAD + DSLOFS atomically
            vm.requestMapSensorWrite()
            assertNotNull(vm.uiState.value.pendingWrite)
            assertEquals(BinWriteOutcome.Success, vm.confirmWrite())
            assertEquals(1, writer.writtenBatches.size)
            assertEquals(listOf("DSLGRAD", "DSLOFS"), writer.writtenBatches.single().second.map { it.first.tableName })

            // LDRXN is written on Boost Request, so Limit Maps offers no editor for it.
            assertFalse(Me7MapSpec.LDRXN in vm.uiState.value.protectionEditor.specs)

            // Protection editor: select LDRQ0DY, scale by 1.10, and write Z-only
            vm.selectSpec(isFuelingGroup = false, spec = Me7MapSpec.LDRQ0DY)
            vm.updateScaleFactorText(isFuelingGroup = false, text = "1.10")
            vm.applyScaleTable(isFuelingGroup = false)
            assertEquals(165.0, vm.uiState.value.protectionEditor.editedMap!!.zAxis[0][0], 1e-6)
            vm.requestTableWrite(isFuelingGroup = false)
            assertEquals(BinWriteOutcome.Success, vm.confirmWrite())
            assertEquals("LDRQ0DY", writer.writtenSingles.single().first.tableName)
            assertEquals(165.0, writer.writtenSingles.single().second.zAxis[0][0], 1e-6)

            // Post-write BIN re-read projects synchronously before advanceUntilIdle()
            val updatedQ0 = q0Def to Map3d(q0.second.xAxis, emptyArray(), arrayOf(arrayOf(210.0, 210.0, 210.0, 210.0)))
            cal.updateState { it.copy(tables = listOf(dslgrad, dslofs, updatedQ0)) }
            assertEquals(210.0, vm.uiState.value.protectionEditor.editedMap!!.zAxis[0][0], 1e-6)

            vm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `a sensor write still says it was written when the BIN is read again meanwhile`(@TempDir tmp: File) =
        withMe7PageAndRereads(tmp) { vm, writer, whileRereading ->
            vm.requestMapSensorWrite()
            whileRereading { vm.confirmWrite() }

            assertEquals(1, writer.writtenBatches.size)
            assertEquals(BinWriteOutcome.Success, vm.uiState.value.mapSensorWriteOutcome)
        }

    @Test
    fun `a confirmed write does not ask again when the BIN is read again meanwhile`(@TempDir tmp: File) =
        withMe7PageAndRereads(tmp) { vm, writer, whileRereading ->
            vm.requestMapSensorWrite()
            whileRereading { vm.confirmWrite() }
            assertNull(vm.uiState.value.pendingWrite, "MAP Sensor")
            assertNull(vm.confirmWrite(), "a second tap has nothing to write")
            assertEquals(1, writer.writtenBatches.size)

            vm.requestTableWrite(isFuelingGroup = false)
            whileRereading { vm.confirmWrite() }
            assertNull(vm.uiState.value.pendingWrite, "Limit Maps")
            assertNull(vm.confirmWrite(), "a second tap has nothing to write")
            assertEquals(1, writer.writtenSingles.size)
        }

    @Test
    fun `a choice on the MAP Sensor and Limit Maps pages stays when the BIN is read again meanwhile`(@TempDir tmp: File) =
        withMe7PageAndRereads(tmp) { vm, _, whileRereading ->
            val state = { vm.uiState.value }
            assertAll(
                { whileRereading { vm.setInitialTab(1) }; assertEquals(1, state().selectedTab, "tab") },
                {
                    whileRereading { vm.selectLimitGroup(LimitMapsGroup.FUELING) }
                    assertEquals(LimitMapsGroup.FUELING, state().selectedLimitGroup, "limit group")
                },
                {
                    whileRereading { vm.requestMapSensorWrite() }
                    assertIs<Me7ProtectionPendingWrite.MapSensor>(state().pendingWrite, "MAP Sensor asks")
                },
                {
                    vm.requestMapSensorWrite()
                    whileRereading { vm.dismissWrite() }
                    assertNull(state().pendingWrite, "cancelled")
                },
                {
                    whileRereading { vm.requestTableWrite(isFuelingGroup = false) }
                    assertIs<Me7ProtectionPendingWrite.TableMap>(state().pendingWrite, "Limit Maps asks")
                },
                {
                    vm.requestMapSensorWrite()
                    vm.confirmWrite()
                    whileRereading { vm.clearMapSensorSuccessOutcome() }
                    assertNull(state().mapSensorWriteOutcome, "message cleared")
                },
            )
        }

    /**
     * Opens the page's view model on a draft and hands [check] a function that runs an action while the view model is
     * halfway through taking over a BIN that was read again. The action either finishes first or waits for the
     * view model; both orders have to end the same.
     */
    private fun withMe7PageAndRereads(
        tmp: File,
        check: (Me7ProtectionViewModel, FakeBinWriteGateway, whileRereading: (() -> Unit) -> Unit) -> Unit,
    ) = runTest {
        val bin = File(tmp, "s4.bin").apply { writeBytes(ByteArray(64)) }
        val dslgradDef = fakeTableDef("DSLGRAD", "DSLGRAD slope", "hPa/V", rows = 1, cols = 1, zAddress = 0x100)
        val dslofsDef = fakeTableDef("DSLOFS", "DSLOFS offset", "hPa", rows = 1, cols = 1, zAddress = 0x102)
        val q0Def = fakeTableDef("LDRQ0DY", "Q0 gain", "%", rows = 1, cols = 1, zAddress = 0x200)
        fun value(v: Double) = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(v)))
        val sensor = listOf(dslgradDef to value(500.0), dslofsDef to value(100.0))
        var q0 = 150.0
        val cal = FakeCalibrationRepository(
            CalibrationState(sensor + (q0Def to value(q0)), listOf(dslgradDef, dslofsDef, q0Def), binFile = bin, mapSource = bin)
        )
        // LDRQ0DY's range is asked for between the view model's read of its state and its store.
        val halfway = AtomicReference<() -> Unit> {}
        val writer = FakeBinWriteGateway(
            WriteTarget.ToDraft(Draft(carId = "s4", number = 1, parent = 0, binFile = bin, createdAt = Instant.EPOCH))
        ).apply {
            encodableRangeResolver = { halfway.getAndSet({}).invoke(); 0.0..300.0 }
        }
        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, writer, FakeCarSettingsRepository()))
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "me7-reread")
            val vm = scope.get<Me7ProtectionViewModel> { parametersOf(ctx) }
            // The file shows its own sensor: a typed constant is what there is to write.
            vm.updateDslgrad("120")
            check(vm, writer) { action ->
                var acting: Thread? = null
                halfway.set {
                    acting = thread {
                        action()
                    }.also { t ->
                        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                        while (t.isAlive && t.state != Thread.State.BLOCKED && System.nanoTime() < deadline) Thread.sleep(1)
                    }
                }
                q0 += 1.0
                cal.updateState { it.copy(tables = sensor + (q0Def to value(q0))) }
                assertNotNull(acting, "the BIN was read again").join(10_000)
            }
            vm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }

    // ── WdkugdnViewModel ──────────────────────────────────────────────────

    @Test
    fun `WdkugdnViewModel parses cam logs and Alpha-N diagnostics asynchronously and cancels cleanly on CarScope close`(
        @TempDir tmp: File
    ) = runTest {
        val bin = File(tmp, "s4.bin").apply { writeBytes(ByteArray(64)) }
        val wdkDef = fakeTableDef("WDKUGDN", "WDKUGDN", "%", rows = 1, cols = 3, zAddress = 0x100)
        val wdkMap = Map3d(arrayOf(2000.0, 4000.0, 6000.0), emptyArray(), arrayOf(arrayOf(40.0, 65.0, 85.0)))
        val msnDef = fakeTableDef("KFWDKMSN", "KFWDKMSN", "%", rows = 3, cols = 3, zAddress = 0x200)
        val msnMap = Map3d(
            arrayOf(50.0, 150.0, 300.0),
            arrayOf(2000.0, 4000.0, 6000.0),
            arrayOf(
                arrayOf(15.0, 45.0, 90.0),
                arrayOf(20.0, 60.0, 95.0),
                arrayOf(25.0, 75.0, 100.0)
            )
        )
        val kfpbrkDef = fakeTableDef("KFPBRK", "KFPBRK", "-", rows = 2, cols = 2, zAddress = 0x300)
        val kfpbrkMap = Map3d(arrayOf(50.0, 150.0), arrayOf(2000.0, 5000.0), arrayOf(arrayOf(1.0, 1.0), arrayOf(1.0, 1.0)))

        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = listOf(wdkDef to wdkMap, msnDef to msnMap, kfpbrkDef to kfpbrkMap),
                tableDefinitions = listOf(wdkDef, msnDef, kfpbrkDef),
                binFile = bin,
                mapSource = bin
            )
        )
        cal.assignSlot(CalibrationMapSlot.WDKUGDN, wdkDef to wdkMap)
        cal.assignSlot(CalibrationMapSlot.KFWDKMSN, msnDef to msnMap)
        cal.assignSlot(CalibrationMapSlot.KFPBRK, kfpbrkDef to kfpbrkMap)

        val gate = CompletableDeferred<Unit>()
        val logsRepo = FakeLogSessionRepository().apply {
            suspendGate = gate
            nextWdkugdnLogs = ParsedWdkugdnLogs(
                logs = listOf(
                    WdkugdnCamLog(
                        name = "cam.csv",
                        samples = listOf(
                            WdkugdnCamSample(2000.0, 99.0, 22.0),
                            WdkugdnCamSample(4000.0, 99.0, 22.0),
                            WdkugdnCamSample(6000.0, 99.0, 0.0)
                        )
                    )
                ),
                excludedNote = "Excluded 1 log without wnwsrm_w: basic.csv."
            )
            nextAlphaNLogs = mapOf(
                Me7LogFileContract.Header.RPM_COLUMN_HEADER to listOf(2000.0, 3000.0, 4000.0, 5000.0, 6000.0),
                Me7LogFileContract.Header.MAF_GRAMS_PER_SECOND_HEADER to listOf(30.0, 60.0, 100.0, 140.0, 170.0),
                Me7LogFileContract.Header.THROTTLE_MODEL_AIRFLOW_HEADER to listOf(27.0, 54.0, 90.0, 126.0, 153.0)
            )
        }
        val writer = FakeBinWriteGateway(
            WriteTarget.ToDraft(Draft(carId = "s4", number = 1, parent = 0, binFile = bin, createdAt = Instant.EPOCH))
        )

        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, writer, logsFactory = { logsRepo }))
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "wdkugdn-test")
            val vm = scope.get<WdkugdnViewModel> { parametersOf(ctx) }

            assertTrue(vm.uiState.value.wdkugdnConfigured)
            assertTrue(vm.uiState.value.kfwdkmsnConfigured)

            val logFile = File(tmp, "cam.csv")
            vm.onToolLogsChanged("rev0:cam.csv", listOf(logFile), "1 log from Rev. 0", hasLogs = true)
            testScheduler.runCurrent()
            assertTrue(vm.uiState.value.logsLoading)
            assertEquals(1, logsRepo.wdkugdnParseCalls)
            assertEquals(1, logsRepo.alphaNParseCalls)

            // Complete gate -> cam angles and Alpha-N diagnostic populate
            gate.complete(Unit)
            advanceUntilIdle()
            assertFalse(vm.uiState.value.logsLoading)
            assertEquals(listOf(22.0, 22.0, 0.0), vm.uiState.value.cam.angles)
            assertEquals("Excluded 1 log without wnwsrm_w: basic.csv.", vm.uiState.value.excludedLogsNote)
            assertNotNull(vm.uiState.value.alphaNResult)
            assertEquals(5, vm.uiState.value.alphaNResult!!.totalSamples)

            // Start a second load and close CarScope mid-flight -> must cancel cleanly
            val gate2 = CompletableDeferred<Unit>()
            logsRepo.suspendGate = gate2
            vm.onToolLogsChanged("rev0:cam2.csv", listOf(File(tmp, "cam2.csv")), "1 log from Rev. 0", hasLogs = true)
            testScheduler.runCurrent()
            scope.close()
            gate2.complete(Unit)
            advanceUntilIdle()
            assertEquals(2, logsRepo.wdkugdnParseCalls)
        } finally {
            koinApp.close()
        }
    }

    // ── LdrpidViewModel ───────────────────────────────────────────────────

    @Test
    fun `LdrpidViewModel derives KFLDRL and KFLDIMX from logs, writes to draft, and blocks Motronic ms-per-rev writes`(
        @TempDir tmp: File
    ) = runTest {
        val bin = File(tmp, "s4.bin").apply { writeBytes(ByteArray(64)) }
        val kfldrlDef = fakeTableDef("KFLDRL", "KFLDRL", "%", rows = 2, cols = 2, xAddress = 0x10, yAddress = 0x20, zAddress = 0x30, xUnit = "%", yUnit = "1/min")
        val kfldrlMap = Map3d(
            arrayOf(30.0, 80.0),
            arrayOf(2500.0, 4500.0),
            arrayOf(arrayOf(30.0, 80.0), arrayOf(30.0, 80.0))
        )
        val kfldimxDef = fakeTableDef("KFLDIMX", "KFLDIMX", "%", rows = 2, cols = 2, xAddress = 0x40, yAddress = 0x50, zAddress = 0x60, xUnit = "mbar", yUnit = "1/min")
        val kfldimxMap = Map3d(
            arrayOf(500.0, 1200.0),
            arrayOf(2500.0, 4500.0),
            arrayOf(arrayOf(40.0, 85.0), arrayOf(40.0, 85.0))
        )

        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = listOf(kfldrlDef to kfldrlMap, kfldimxDef to kfldimxMap),
                tableDefinitions = listOf(kfldrlDef, kfldimxDef),
                binFile = bin,
                mapSource = bin
            )
        )
        cal.assignSlot(CalibrationMapSlot.KFLDRL, kfldrlDef to kfldrlMap)
        cal.assignSlot(CalibrationMapSlot.KFLDIMX, kfldimxDef to kfldimxMap)

        val writer = FakeBinWriteGateway(
            WriteTarget.ToDraft(Draft(carId = "s4", number = 1, parent = 0, binFile = bin, createdAt = Instant.EPOCH))
        )

        // Synthetic WOT log with rising boost across two duty points at both RPMs
        val logsRepo = FakeLogSessionRepository().apply {
            nextLdrpidLogs = EcuLogAdapter.ParsedLdrpidLogs(
                me7FormatValues = mapOf(
                    Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER to (0 until 12).map { it * 0.1 },
                    Me7LogFileContract.Header.RPM_COLUMN_HEADER to listOf(2500.0, 2500.0, 2500.0, 2500.0, 2500.0, 2500.0, 4500.0, 4500.0, 4500.0, 4500.0, 4500.0, 4500.0),
                    Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to List(12) { 99.5 },
                    Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER to listOf(30.0, 30.0, 30.0, 80.0, 80.0, 80.0, 30.0, 30.0, 30.0, 80.0, 80.0, 80.0),
                    Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER to List(12) { 1000.0 },
                    Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to listOf(1400.0, 1410.0, 1420.0, 2100.0, 2110.0, 2120.0, 1500.0, 1510.0, 1520.0, 2300.0, 2310.0, 2320.0),
                    Me7LogFileContract.Header.REQUESTED_PRESSURE_HEADER to List(12) { 2100.0 },
                    Me7LogFileContract.Header.SELECTED_GEAR_HEADER to List(12) { 3.0 }
                ),
                setpointLine = "Boost setpoint read from pssol_w"
            )
        }

        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, writer, logsFactory = { logsRepo }))
        )
        try {
            // 1) ME7 flow: derives maps, supports writing both KFLDRL and KFLDIMX
            val me7Ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (me7Scope, _) = MxTKoin.openCarScope(koinApp.koin, me7Ctx, "ldrpid-me7")
            val vm = me7Scope.get<LdrpidViewModel> { parametersOf(me7Ctx) }

            assertNull(vm.uiState.value.writeBlockReason)
            vm.onToolLogsChanged("rev0:wot.csv", listOf(File(tmp, "wot.csv")), "1 log from Rev. 0", hasLogs = true)
            advanceUntilIdle()

            assertEquals(1, logsRepo.ldrpidParseCalls)
            assertNotNull(vm.uiState.value.kfldrlMap)
            assertNotNull(vm.uiState.value.kfldimxMap)
            assertTrue(vm.uiState.value.canWriteKfldrlBase)
            assertTrue(vm.uiState.value.canWriteKfldimxBase)
            assertEquals("Boost setpoint read from pssol_w", vm.uiState.value.setpointLine)

            vm.requestWriteKfldrl()
            assertEquals(BinWriteOutcome.Success, vm.confirmWrite())
            assertEquals("KFLDRL", writer.writtenSingles.last().first.tableName)

            vm.requestWriteKfldimx()
            assertEquals(BinWriteOutcome.Success, vm.confirmWrite())
            assertEquals(listOf("KFLDIMX"), writer.writtenBatches.single().second.map { it.first.tableName })

            // 2) Motronic fail-closed check: never loads mbar logs and blocks all writes
            val motronicCtx = CarContext.forPlatform(EcuPlatform.MOTRONIC)
            val (motScope, _) = MxTKoin.openCarScope(koinApp.koin, motronicCtx, "ldrpid-motronic")
            val motVm = motScope.get<LdrpidViewModel> { parametersOf(motronicCtx) }

            assertNotNull(motVm.uiState.value.writeBlockReason)
            val callsBefore = logsRepo.ldrpidParseCalls
            motVm.onToolLogsChanged("rev0:wot.csv", listOf(File(tmp, "wot.csv")), "1 log from Rev. 0", hasLogs = true)
            advanceUntilIdle()
            assertEquals(callsBefore, logsRepo.ldrpidParseCalls, "Motronic must not run mbar LDRPID log derivation")
            assertFalse(motVm.uiState.value.canWriteKfldrlBase)
            assertFalse(motVm.uiState.value.canWriteKfldimxBase)
            motVm.requestWriteKfldrl()
            assertNull(motVm.uiState.value.pendingWrite)
            assertTrue(motVm.uiState.value.writeKfldrlOutcome is BinWriteOutcome.Error)

            vm.close()
            motVm.close()
            me7Scope.close()
            motScope.close()
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `LdrpidViewModel refuses write with NOTHING_TO_WRITE when no RPM row has rising boost`(
        @TempDir tmp: File
    ) = runTest {
        val bin = File(tmp, "s4.bin").apply { writeBytes(ByteArray(64)) }
        val kfldrlDef = fakeTableDef("KFLDRL", "KFLDRL", "%", rows = 1, cols = 2, xUnit = "%", yUnit = "1/min")
        val kfldrlMap = Map3d(arrayOf(30.0, 80.0), arrayOf(2500.0), arrayOf(arrayOf(30.0, 80.0)))
        val kfldimxDef = fakeTableDef("KFLDIMX", "KFLDIMX", "%", rows = 1, cols = 2, xUnit = "mbar", yUnit = "1/min")
        val kfldimxMap = Map3d(arrayOf(500.0, 1200.0), arrayOf(2500.0), arrayOf(arrayOf(40.0, 85.0)))

        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = listOf(kfldrlDef to kfldrlMap, kfldimxDef to kfldimxMap),
                tableDefinitions = listOf(kfldrlDef, kfldimxDef),
                binFile = bin,
                mapSource = bin
            )
        )
        cal.assignSlot(CalibrationMapSlot.KFLDRL, kfldrlDef to kfldrlMap)
        cal.assignSlot(CalibrationMapSlot.KFLDIMX, kfldimxDef to kfldimxMap)

        val logsRepo = FakeLogSessionRepository().apply {
            // Flat boost across duty (non-rising) -> every row kept from BIN -> nothingToWrite = true
            nextLdrpidLogs = EcuLogAdapter.ParsedLdrpidLogs(
                me7FormatValues = mapOf(
                    Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER to listOf(0.0, 0.1, 0.2, 0.3),
                    Me7LogFileContract.Header.RPM_COLUMN_HEADER to listOf(2500.0, 2500.0, 2500.0, 2500.0),
                    Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to listOf(99.5, 99.5, 99.5, 99.5),
                    Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER to listOf(30.0, 30.0, 80.0, 80.0),
                    Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER to listOf(1000.0, 1000.0, 1000.0, 1000.0),
                    Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to listOf(1800.0, 1800.0, 1600.0, 1600.0),
                    Me7LogFileContract.Header.REQUESTED_PRESSURE_HEADER to listOf(2000.0, 2000.0, 2000.0, 2000.0),
                    Me7LogFileContract.Header.SELECTED_GEAR_HEADER to listOf(3.0, 3.0, 3.0, 3.0)
                )
            )
        }
        val writer = FakeBinWriteGateway(
            WriteTarget.ToDraft(Draft(carId = "s4", number = 1, parent = 0, binFile = bin, createdAt = Instant.EPOCH))
        )

        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, writer, logsFactory = { logsRepo }))
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "ldrpid-kept")
            val vm = scope.get<LdrpidViewModel> { parametersOf(ctx) }

            vm.onToolLogsChanged("rev0:flat.csv", listOf(File(tmp, "flat.csv")), "1 log from Rev. 0", hasLogs = true)
            advanceUntilIdle()

            assertTrue(vm.uiState.value.nothingToWrite)
            vm.requestWriteKfldrl()
            assertNull(vm.uiState.value.pendingWrite)
            assertEquals(BinWriteOutcome.Error(LDRPID_NOTHING_TO_WRITE), vm.uiState.value.writeKfldrlOutcome)
            assertEquals(0, writer.writtenSingles.size)

            val q2Def = fakeTableDef("KFLDRQ2", "KFLDRQ2", "%", rows = 1, cols = 2)
            val q2ZOnly = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(5.0, 7.5)))
            assertEquals(BinWriteOutcome.Success, vm.writePidGainsBatch(listOf(q2Def to q2ZOnly)))
            assertEquals(1, writer.writtenBatches.size)
            assertEquals("KFLDRQ2", writer.writtenBatches.single().second.single().first.tableName)

            vm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `LdrpidViewModel clears derived maps reliably when KFLDIMX re-parse races with concurrent UI state updates`(
        @TempDir tmp: File
    ) = runTest {
        val bin = File(tmp, "race.bin").apply { writeBytes(ByteArray(64)) }
        val kfldrlDef = fakeTableDef("KFLDRL", "KFLDRL", "%", rows = 2, cols = 3, xUnit = "%", yUnit = "1/min")
        val kfldrlMap = Map3d(
            arrayOf(20.0, 50.0, 80.0),
            arrayOf(2500.0, 4500.0),
            arrayOf(arrayOf(20.0, 50.0, 80.0), arrayOf(22.0, 52.0, 82.0))
        )
        val kfldimxDef = fakeTableDef("KFLDIMX", "KFLDIMX", "%", rows = 2, cols = 3, xUnit = "mbar", yUnit = "1/min")
        fun imxMap(offset: Double) = Map3d(
            arrayOf(400.0, 800.0, 1200.0),
            arrayOf(2500.0, 4500.0),
            arrayOf(arrayOf(30.0 + offset, 55.0 + offset, 80.0 + offset), arrayOf(32.0 + offset, 57.0 + offset, 82.0 + offset))
        )
        val initialImx = imxMap(0.0)
        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = listOf(kfldrlDef to kfldrlMap, kfldimxDef to initialImx),
                tableDefinitions = listOf(kfldrlDef, kfldimxDef),
                binFile = bin,
                mapSource = bin
            )
        )
        cal.assignSlot(CalibrationMapSlot.KFLDRL, kfldrlDef to kfldrlMap)
        cal.assignSlot(CalibrationMapSlot.KFLDIMX, kfldimxDef to initialImx)

        val logsRepo = FakeLogSessionRepository().apply {
            nextLdrpidLogs = EcuLogAdapter.ParsedLdrpidLogs(
                me7FormatValues = mapOf(
                    Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER to listOf(0.0, 0.1, 0.2, 0.3, 0.4, 0.5),
                    Me7LogFileContract.Header.RPM_COLUMN_HEADER to listOf(2500.0, 2500.0, 2500.0, 4500.0, 4500.0, 4500.0),
                    Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to List(6) { 99.5 },
                    Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER to listOf(20.0, 50.0, 80.0, 20.0, 50.0, 80.0),
                    Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER to List(6) { 1000.0 },
                    Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to listOf(1400.0, 1900.0, 2400.0, 1450.0, 1950.0, 2450.0),
                    Me7LogFileContract.Header.REQUESTED_PRESSURE_HEADER to List(6) { 2200.0 },
                    Me7LogFileContract.Header.SELECTED_GEAR_HEADER to List(6) { 3.0 }
                )
            )
        }

        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, logsFactory = { logsRepo }))
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "ldrpid-race")
            val vm = scope.get<LdrpidViewModel> { parametersOf(ctx) }

            val running = java.util.concurrent.atomic.AtomicBoolean(true)
            val contender = Thread {
                var i = 0
                while (running.get()) {
                    vm.selectTab(i++ and 3)
                }
            }.apply { start() }
            try {
                repeat(200) { iter ->
                    vm.onToolLogsChanged("rev0:iter-$iter", listOf(File(tmp, "pull.csv")), "1 log", hasLogs = true)
                    advanceUntilIdle()
                    assertNotNull(vm.uiState.value.kfldimxMap, "Derived KFLDIMX should populate on iter $iter")

                    val updatedImx = imxMap((iter + 1) * 0.5)
                    cal.assignSlot(CalibrationMapSlot.KFLDIMX, kfldimxDef to updatedImx)
                    assertNull(
                        vm.uiState.value.kfldimxMap,
                        "Updated KFLDIMX from BIN re-parse MUST clear derived tables even under concurrent UI state updates (iter $iter)"
                    )
                }
            } finally {
                running.set(false)
                contender.join(5_000)
            }

            vm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }
}
