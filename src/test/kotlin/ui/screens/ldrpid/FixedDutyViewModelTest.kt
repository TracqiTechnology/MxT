package ui.screens.ldrpid

import data.contract.Me7LogFileContract.Header
import data.model.EcuPlatform
import data.project.Car
import data.project.CarContext
import data.project.Revision
import data.project.draft.Draft
import data.project.draft.FirstDraftWrite
import data.project.draft.WriteTarget
import di.FakeBinWriteGateway
import di.FakeCalibrationRepository
import di.FakeLogSessionRepository
import di.FakeProjectWorkspaceRepository
import di.MxTKoin
import di.TestDispatcherProvider
import di.fakeMxTModule
import di.fakeTableDef
import domain.math.map.Map3d
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import domain.port.ProjectWorkspaceState
import domain.port.WorkspaceOpenDraft
import domain.port.WorkspaceRevisionBin
import domain.session.CarSession
import ecu.api.EcuLogAdapter
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import java.io.File
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class FixedDutyViewModelTest {
    // Verify-Guard: ui.screens.ldrpid.FixedDutyViewModelTest#writer failure leaves the draft and band intact and shows the gateway error - pins failed-write behavior while changing the gateway call
    @Test
    fun `writer failure leaves the draft and band intact and shows the gateway error`(@TempDir dir: File) = runTest {
        page(dir) { vm, _, _, writer, draft, _ ->
            advanceUntilIdle()
            assertEquals(FixedDutyBandMode.Finish, vm.uiState.value.bandMode)
            vm.setFixedDutyRun(true)
            val mode = FixedDutyBandMode.Next(0)
            assertEquals(mode, vm.uiState.value.bandMode)
            val before = draft.binFile.readBytes()
            vm.requestRunWrite(WriteTarget.ToDraft(draft))
            assertNotNull(vm.uiState.value.pendingSweepWrite, vm.uiState.value.writeOutcome.toString())
            val failed = BinWriteOutcome.Error("Could not replace the draft BIN.")
            writer.nextBatchOutcome = failed
            assertEquals(failed, vm.confirmSweepWrite())
            assertEquals(failed, vm.uiState.value.writeOutcome)
            assertEquals(mode, vm.uiState.value.bandMode)
            assertNull(vm.uiState.value.pendingSweepWrite)
            assertEquals(0L, writer.commitCount.value)
            assertEquals(WriteTarget.ToDraft(draft), writer.resolveWriteTarget())
            assertContentEquals(before, draft.binFile.readBytes())
        }
    }

    @Test
    fun `a sweep commit allows calibration publication to enter the view model`(@TempDir dir: File) = runTest {
        page(dir) { vm, calibration, _, writer, draft, _ ->
            advanceUntilIdle()
            vm.requestRunWrite(WriteTarget.ToDraft(draft))
            assertNotNull(vm.uiState.value.pendingSweepWrite, vm.uiState.value.writeOutcome.toString())
            val publisher = Executors.newSingleThreadExecutor()
            try {
                writer.beforeWriteBatchToDraft = {
                    val publication = publisher.submit {
                        calibration.updateState { it.copy(mapSelectionVersion = it.mapSelectionVersion + 1) }
                    }
                    try {
                        publication.get(5, TimeUnit.SECONDS)
                    } catch (e: TimeoutException) {
                        throw AssertionError("Calibration publication waited for the sweep write's state lock", e)
                    }
                }
                assertEquals(BinWriteOutcome.Success, vm.confirmSweepWrite())
                assertEquals(1L, writer.commitCount.value)
                assertEquals(BinWriteOutcome.Success, vm.uiState.value.writeOutcome)
            } finally {
                publisher.shutdownNow()
            }
        }
    }

    @Test
    fun `workspace publication before calibration keeps the sweep editor on the first write`(@TempDir dir: File) = runTest {
        page(dir, heldDraft = true) { vm, calibration, workspace, _, previous, _ ->
            advanceUntilIdle()
            val edited = Map3d(arrayOf(800.0), arrayOf(3000.0), arrayOf(arrayOf(850.0)))
            vm.editSweepMap(FixedDutyMap.CUT, edited)
            vm.tickSweepMap(FixedDutyMap.CUT, false)
            vm.setFixedDutyRun(true)
            val next = previous.copy(number = 2, binFile = File(dir, "R2.bin").apply { writeBytes(byteArrayOf(2)) })
            workspace.updateState {
                it.copy(binFile = next.binFile, openDraft = WorkspaceOpenDraft(next.number, 0, next.binFile))
            }
            advanceUntilIdle()
            assertEquals(edited, vm.uiState.value.sweepEdits[FixedDutyMap.CUT], "Workspace metadata arrived before the new calibration")

            calibration.updateState {
                it.copy(binFile = next.binFile, firstDraftWrite = FirstDraftWrite(previous.binFile, next))
            }
            advanceUntilIdle()
            calibration.updateState { it.copy(mapSource = next.binFile) }
            advanceUntilIdle()
            val reloaded = vm.uiState.value
            assertEquals(2, reloaded.fixedDuty?.revision)
            assertEquals(edited, reloaded.sweepEdits[FixedDutyMap.CUT])
            assertEquals(false, reloaded.sweepTicks[FixedDutyMap.CUT])
            assertTrue(reloaded.fixedDutyRun)
        }
    }

    @Test
    fun `declared run guards without decoded tables refuse a write`(@TempDir dir: File) = runTest {
        page(dir) { vm, calibration, _, writer, draft, _ ->
            val full = calibration.state.value.tables
            for (symbol in listOf("CWMDAPP", "TVLDMX")) {
                calibration.updateState { state -> state.copy(tables = full.filterNot { it.first.tableName == symbol }) }
                advanceUntilIdle()
                vm.requestRunWrite(WriteTarget.ToDraft(draft))
                assertEquals(BinWriteOutcome.Error("Cannot read $symbol in this file."), vm.uiState.value.writeOutcome)
                assertNull(vm.uiState.value.pendingSweepWrite)
                assertEquals(0L, writer.commitCount.value)
            }
        }
    }

    // Verify-Guard: ui.screens.ldrpid.FixedDutyViewModelTest#Fixed-duty run tick resets when selection changes - pins the editor reset on another log selection
    @Test
    fun `Fixed-duty run tick resets when selection changes`(@TempDir dir: File) = runTest {
        page(dir) { vm, _, _, _, _, _ ->
            val first = File(dir, "baseline.csv")
            val second = File(dir, "steady-duty.csv")
            vm.onToolLogsChanged("baseline", listOf(first), "Baseline", hasLogs = true)
            advanceUntilIdle()
            assertEquals(FixedDutyBandMode.Finish, vm.uiState.value.bandMode)
            vm.setFixedDutyRun(true)
            assertEquals(FixedDutyBandMode.Next(0), vm.uiState.value.bandMode)
            vm.onToolLogsChanged("baseline", listOf(first), "Baseline", hasLogs = true)
            assertTrue(vm.uiState.value.fixedDutyRun)
            vm.onToolLogsChanged("steady-duty", listOf(second), "Steady duty", hasLogs = true)
            advanceUntilIdle()
            assertEquals(false, vm.uiState.value.fixedDutyRun)
            assertEquals(FixedDutyBandMode.Finish, vm.uiState.value.bandMode)
        }
    }

    // Verify-Guard: ui.screens.ldrpid.FixedDutyViewModelTest#switching BIN during an ancestry read cannot publish the old run - pins ancestry load invalidation during replacement
    @Test
    fun `switching BIN during an ancestry read cannot publish the old run`(@TempDir dir: File) = runTest {
        page(dir, heldDraft = true) { vm, calibration, workspace, _, _, stock ->
            val observed = mutableListOf<Int?>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                vm.uiState.collect { observed += it.fixedDuty?.revision }
            }
            var reads = 0
            calibration.beforeReadTablesFromBin = { file ->
                assertEquals(stock, file)
                reads++
                workspace.updateState { it.copy(openDraft = null, binFile = stock) }
                calibration.updateState { it.copy(binFile = stock, mapSource = stock) }
            }
            advanceUntilIdle()
            assertEquals(1, reads, "The old load must already be reading its parent when the BIN changes")
            assertTrue(1 !in observed, "The old draft's context was published: $observed")
            assertEquals(0, vm.uiState.value.fixedDuty?.revision)
            assertNull(vm.uiState.value.fixedDuty?.activeDuty)
        }
    }

    @Test
    fun `typed sweep edits do not follow a switch to another BIN`(@TempDir dir: File) = runTest {
        page(dir) { vm, calibration, workspace, _, _, stock ->
            advanceUntilIdle()
            vm.editSweepMap(FixedDutyMap.CUT, Map3d(arrayOf(800.0), arrayOf(3000.0), arrayOf(arrayOf(850.0))))
            vm.tickSweepMap(FixedDutyMap.CUT, false)
            workspace.updateState { it.copy(openDraft = null, binFile = stock) }
            calibration.updateState { it.copy(binFile = stock, mapSource = stock) }
            advanceUntilIdle()
            assertEquals(0, vm.uiState.value.fixedDuty?.revision)
            assertTrue(vm.uiState.value.sweepEdits.isEmpty(), "A cut typed for Rev. 1 is offered for Rev. 0")
            assertTrue(vm.uiState.value.sweepTicks.isEmpty(), "A tick set for Rev. 1 is kept for Rev. 0")
        }
    }

    @Test
    fun `a typed KFLDRL comes back with its strategy after the car is saved`(@TempDir dir: File) = runTest {
        page(dir) { vm, _, workspace, _, _, _ ->
            vm.onToolLogsChanged("pull", listOf(File(dir, "pull.csv")), "Pull", hasLogs = true)
            advanceUntilIdle()
            val typed = Map3d(assertNotNull(vm.uiState.value.kfldrlMap)).also { it.zAxis[0][1] = 12.5 }
            vm.editKfldrl(typed)
            for (feedForward in listOf(true, false)) {
                workspace.publishSavedCar()
                vm.setFeedForward(feedForward)
                advanceUntilIdle()
                assertEquals(feedForward, vm.uiState.value.feedForward)
                assertNotNull(vm.uiState.value.proposal)
            }
            assertEquals(typed, vm.uiState.value.editedKfldrl)
        }
    }

    @Test
    fun `a run is written when the car is saved around its question`(@TempDir dir: File) = runTest {
        page(dir) { vm, _, workspace, writer, draft, _ ->
            advanceUntilIdle()
            workspace.publishSavedCar()
            vm.requestRunWrite(WriteTarget.ToDraft(draft))
            assertNotNull(vm.uiState.value.pendingSweepWrite, vm.uiState.value.writeOutcome.toString())
            workspace.publishSavedCar()
            advanceUntilIdle()
            assertEquals(BinWriteOutcome.Success, vm.confirmSweepWrite())
            assertEquals(1L, writer.commitCount.value)
        }
    }

    @Test
    fun `a write clears the calculated tables while the revisions are still read`(@TempDir dir: File) = runTest {
        page(dir) { vm, calibration, _, _, _, _ ->
            vm.onToolLogsChanged("pull", listOf(File(dir, "pull.csv")), "Pull", hasLogs = true)
            advanceUntilIdle()
            assertNotNull(vm.uiState.value.proposal)
            // Another map was written a moment ago, so what the revisions hold is being read again.
            calibration.updateState { it.copy(tables = it.tables + otherMap()) }
            assertTrue(vm.uiState.value.fixedDutyLoading)

            val drl = assertNotNull(vm.uiState.value.kfldrlPair)
            val written = drl.first to Map3d(drl.second).also { it.zAxis[0][1] = 12.5 }
            calibration.updateState { state -> state.copy(tables = state.tables.map { if (it.first == drl.first) written else it }) }
            calibration.assignSlot(CalibrationMapSlot.KFLDRL, written)
            advanceUntilIdle()

            val state = vm.uiState.value
            assertEquals(written, state.kfldrlPair)
            assertNull(state.proposal, "The logs were read again without Reload")
            assertEquals(written, state.fixedDuty?.current?.kfldrl)
            assertEquals(false, state.fixedDutyLoading)
        }
    }

    @Test
    fun `another map written while the logs are read leaves the page with its tables`(@TempDir dir: File) = runTest {
        page(dir) { vm, calibration, _, _, _, _ ->
            advanceUntilIdle()
            vm.onToolLogsChanged("pull", listOf(File(dir, "pull.csv")), "Pull", hasLogs = true)
            assertTrue(vm.uiState.value.showProgress)
            calibration.updateState { it.copy(tables = it.tables + otherMap()) }
            advanceUntilIdle()
            assertEquals(false, vm.uiState.value.showProgress, "The page still says that it reads the logs")
            assertNotNull(vm.uiState.value.proposal)
        }
    }

    @Test
    fun `unpredicted positive run reports cut map symbol without blocking the write`(@TempDir dir: File) = runTest {
        val draft = Draft("me7", 1, 0, File(dir, "R1.bin").apply { writeBytes(byteArrayOf(1)) }, Instant.EPOCH)
        val stock = File(dir, "R0.bin").apply { writeBytes(byteArrayOf(0)) }
        val car = Car("me7", "owner", "551M", EcuPlatform.ME7, createdAt = Instant.EPOCH.toString(), revisions = listOf(
            Revision(0, "Stock", binFileName = stock.name, sourceFileName = stock.name, createdAt = Instant.EPOCH.toString())
        ))
        val drl = fakeTableDef("KFLDRL", "KFLDRL", "%", rows = 3, cols = 3, xUnit = "%", yUnit = "1/min")
        val imx = fakeTableDef("KFLDIMX", "KFLDIMX", "%", rows = 3, cols = 3, xUnit = "mbar", yUnit = "1/min")
        val cut = fakeTableDef("KFDLULS", "KFDLULS", "hPa", rows = 3, cols = 2, xUnit = "hPa", yUnit = "1/min")
        val codeword = fakeTableDef("CWMDAPP", "CWMDAPP", "", rows = 1, cols = 1, xUnit = "", yUnit = "")
        val limit = fakeTableDef("TVLDMX", "TVLDMX", "%", rows = 1, cols = 1, xUnit = "", yUnit = "")
        val rpms = arrayOf(2500.0, 3500.0, 4500.0)
        val drlMap = Map3d(arrayOf(0.0, 10.0, 20.0), rpms, Array(3) { arrayOf(0.0, 10.0, 20.0) })
        val imxMap = Map3d(arrayOf(200.0, 500.0, 800.0), rpms, Array(3) { arrayOf(15.0, 25.0, 40.0) })
        val cutMap = Map3d(arrayOf(1200.0, 2000.0), rpms, Array(3) { arrayOf(300.0, 300.0) })
        val tables = listOf(
            drl to drlMap,
            imx to imxMap,
            cut to cutMap,
            codeword to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.0))),
            limit to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(95.0))),
        )
        val calibration = FakeCalibrationRepository(CalibrationState(
            binFile = draft.binFile, mapSource = draft.binFile, tables = tables, tableDefinitions = tables.map { it.first }
        )).apply {
            assignSlot(CalibrationMapSlot.KFLDRL, drl to drlMap)
            assignSlot(CalibrationMapSlot.KFLDIMX, imx to imxMap)
            revisionBins[car.id to 0] = stock
            binTables[stock] = tables
        }
        val workspace = FakeProjectWorkspaceRepository(ProjectWorkspaceState(
            openCarId = car.id,
            binFile = draft.binFile,
            revisions = listOf(WorkspaceRevisionBin(0, "Stock", false, stock)),
            openDraft = WorkspaceOpenDraft(1, 0, draft.binFile)
        ))
        val writer = FakeBinWriteGateway(WriteTarget.ToDraft(draft))
        val dispatchers = TestDispatcherProvider(StandardTestDispatcher(testScheduler))
        // Logged 10 % duty across 3 RPM rows (>=3 rows each), but NO requested pressure -> no overboost prediction for 20 %.
        val logRpms = rpms.flatMap { r -> List(4) { r } }
        val logs = FakeLogSessionRepository().apply {
            nextLdrpidLogs = EcuLogAdapter.ParsedLdrpidLogs(me7FormatValues = mapOf(
                Header.TIME_STAMP_COLUMN_HEADER to List(logRpms.size) { it * 0.1 },
                Header.RPM_COLUMN_HEADER to logRpms,
                Header.THROTTLE_PLATE_ANGLE_HEADER to List(logRpms.size) { 95.0 },
                Header.WASTEGATE_DUTY_CYCLE_HEADER to List(logRpms.size) { 10.0 },
                Header.BAROMETRIC_PRESSURE_HEADER to List(logRpms.size) { 1000.0 },
                Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to List(logRpms.size) { 1500.0 },
            ))
        }
        val koin = MxTKoin.createApplication(listOf(fakeMxTModule(
            dispatchers, calibration, binWriter = writer, workspace = workspace, logsFactory = { logs }
        )))
        val context = CarContext.forCar(car)
        val (scope, _) = MxTKoin.openCarScope(koin.koin, context, "unpredicted-cut-vm")
        try {
            val session = scope.get<CarSession> { parametersOf(context) }
            LdrpidViewModel(session).use { vm ->
                val logFile = File(dir, "pull.csv").apply { writeText("stub") }
                vm.onToolLogsChanged("rev0:pull.csv", listOf(logFile), "1 log", hasLogs = true, mapOf(logFile to 0))
                vm.setFixedDutyRun(true)
                advanceUntilIdle()
                val state = vm.uiState.value
                assertNull(vm.previewRunCut(state, 20))
                assertEquals("KFDLULS", vm.previewRunCutUnpredictedSymbol(state, 20))
                assertNull(vm.previewRunCutUnpredictedSymbol(state, 0))
                // Notice must not block the write: 20 % run writes KFLDRL and leaves KFDLULS untouched.
                vm.requestRunWrite(WriteTarget.ToDraft(draft), 20)
                val pending = assertNotNull(vm.uiState.value.pendingSweepWrite, vm.uiState.value.writeOutcome.toString())
                assertEquals(listOf("KFLDRL"), pending.names)
                assertEquals(BinWriteOutcome.Success, vm.confirmSweepWrite())
            }
        } finally {
            scope.close()
            koin.close()
        }
    }

    @Test
    fun `another KFLDIMX leaves the page knowing its revision`(@TempDir dir: File) = runTest {
        for (reading in listOf(false, true)) page(dir) { vm, calibration, _, _, _, _ ->
            if (!reading) advanceUntilIdle()
            val imx = assertNotNull(vm.uiState.value.kfldimxPair)
            val picked = imx.first to Map3d(imx.second).also { it.zAxis[0][1] = 30.0 }
            calibration.assignSlot(CalibrationMapSlot.KFLDIMX, picked)
            calibration.updateState { it.copy(mapSelectionVersion = it.mapSelectionVersion + 1) }
            advanceUntilIdle()
            assertEquals(picked, vm.uiState.value.kfldimxPair)
            assertEquals(1, vm.uiState.value.fixedDuty?.revision, "reading=$reading")
            assertEquals(false, vm.uiState.value.fixedDutyLoading, "reading=$reading")
        }
    }

    /** A map that Boost Control does not read. */
    private fun otherMap() = fakeTableDef("KFMIOP", "KFMIOP", "%", rows = 1, cols = 1, xUnit = "%", yUnit = "1/min") to
        Map3d(arrayOf(100.0), arrayOf(3000.0), arrayOf(arrayOf(89.0)))

    /** What any save of the car publishes: a new draft version, and here Rev. 0 marked as the one on the car. */
    private fun FakeProjectWorkspaceRepository.publishSavedCar() = updateState { state ->
        state.copy(
            draftVersion = state.draftVersion + 1,
            revisions = state.revisions.map { it.copy(onTheCar = !it.onTheCar) }
        )
    }

    private fun TestScope.page(
        dir: File,
        heldDraft: Boolean = false,
        check: TestScope.(LdrpidViewModel, FakeCalibrationRepository, FakeProjectWorkspaceRepository, FakeBinWriteGateway, Draft, File) -> Unit
    ) {
        val draft = Draft("me7", 1, 0, File(dir, "R1.bin").apply { writeBytes(byteArrayOf(1)) }, Instant.EPOCH)
        val stock = File(dir, "R0.bin").apply { writeBytes(byteArrayOf(0)) }
        val car = Car("me7", "owner", "551M", EcuPlatform.ME7, createdAt = Instant.EPOCH.toString(), revisions = listOf(
            Revision(0, "Stock", binFileName = stock.name, sourceFileName = stock.name, createdAt = Instant.EPOCH.toString())
        ))
        val drl = fakeTableDef("KFLDRL", "KFLDRL", "%", rows = 1, cols = 3, xUnit = "%", yUnit = "1/min")
        val imx = fakeTableDef("KFLDIMX", "KFLDIMX", "%", rows = 1, cols = 3, xUnit = "mbar", yUnit = "1/min")
        val original = Map3d(arrayOf(0.0, 10.0, 20.0), arrayOf(3000.0), arrayOf(arrayOf(0.0, 10.0, 20.0)))
        val active = if (heldDraft) Map3d(original).also { it.zAxis[0].fill(10.0) } else original
        val integral = Map3d(arrayOf(200.0, 500.0, 800.0), arrayOf(3000.0), arrayOf(arrayOf(15.0, 25.0, 40.0)))
        val codeword = fakeTableDef("CWMDAPP", "CWMDAPP", "", rows = 1, cols = 1, xUnit = "", yUnit = "")
        val limit = fakeTableDef("TVLDMX", "TVLDMX", "%", rows = 1, cols = 1, xUnit = "", yUnit = "")
        val guards = listOf(
            codeword to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.0))),
            limit to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(95.0)))
        )
        val tables = listOf(drl to active, imx to integral) + guards
        val calibration = FakeCalibrationRepository(CalibrationState(
            binFile = draft.binFile, mapSource = draft.binFile, tables = tables, tableDefinitions = tables.map { it.first }
        )).apply {
            assignSlot(CalibrationMapSlot.KFLDRL, drl to active)
            assignSlot(CalibrationMapSlot.KFLDIMX, imx to integral)
            revisionBins[car.id to 0] = stock
            binTables[stock] = listOf(drl to original) + guards
        }
        val workspace = FakeProjectWorkspaceRepository(ProjectWorkspaceState(
            openCarId = car.id,
            binFile = draft.binFile,
            revisions = listOf(WorkspaceRevisionBin(0, "Stock", false, stock)),
            openDraft = WorkspaceOpenDraft(1, 0, draft.binFile)
        ))
        val writer = FakeBinWriteGateway(WriteTarget.ToDraft(draft))
        val dispatchers = TestDispatcherProvider(StandardTestDispatcher(testScheduler))
        val logs = FakeLogSessionRepository().apply {
            nextLdrpidLogs = EcuLogAdapter.ParsedLdrpidLogs(me7FormatValues = mapOf(
                Header.TIME_STAMP_COLUMN_HEADER to listOf(0.0, 0.1, 0.2),
                Header.RPM_COLUMN_HEADER to List(3) { 3000.0 },
                Header.THROTTLE_PLATE_ANGLE_HEADER to List(3) { 95.0 },
                Header.WASTEGATE_DUTY_CYCLE_HEADER to listOf(5.0, 10.0, 15.0),
                Header.BAROMETRIC_PRESSURE_HEADER to List(3) { 1000.0 },
                Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to listOf(1350.0, 1400.0, 1500.0),
                Header.REQUESTED_PRESSURE_HEADER to List(3) { 1600.0 }
            ))
        }
        val koin = MxTKoin.createApplication(listOf(fakeMxTModule(
            dispatchers, calibration, binWriter = writer, workspace = workspace, logsFactory = { logs }
        )))
        val context = CarContext.forCar(car)
        val (scope, _) = MxTKoin.openCarScope(koin.koin, context, "fixed-duty-vm")
        try {
            val session = scope.get<CarSession> { parametersOf(context) }
            LdrpidViewModel(session).use { vm -> check(vm, calibration, workspace, writer, draft, stock) }
        } finally {
            scope.close()
            koin.close()
        }
    }
}
