package di

import data.contract.Med17LogFileContract.Header
import data.model.EcuPlatform
import data.project.CarContext
import data.project.draft.Draft
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.fueltrim.FuelTrimSettings
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import domain.port.FuelTrimLogOutcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import ui.screens.fueltrim.FuelTrimUiState
import ui.screens.fueltrim.FuelTrimViewModel
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pure fake-backed unit tests for [FuelTrimViewModel] — zero real BIN/XDF/CSV disk parsing,
 * zero `java.util.prefs`, deterministic virtual time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FuelTrimViewModelTest {

    private fun syntheticRkwTable(name: String, description: String): Pair<data.parser.xdf.TableDefinition, Map3d> {
        val x = arrayOf(20.0, 40.0, 60.0)
        val y = arrayOf(1500.0, 2500.0, 3500.0)
        val z = Array(3) { Array(3) { 1.0 } }
        return fakeTableDef(name, description, "factor", rows = 3, cols = 3) to Map3d(x, y, z)
    }

    private fun syntheticMed17Logs(includeWotSamples: Boolean = true): Map<Header, List<Double>> {
        val count = 20
        val times = MutableList(count) { it * 0.1 }
        val rpms = MutableList(count) { 2500.0 }
        val loads = MutableList(count) { 40.0 }
        val stft = MutableList(count) { 1.08 } // +8% trim -> exceeds default 3% threshold
        val ltft = MutableList(count) { 1.00 }
        val reqLambda = MutableList(count) { 1.0 }
        val actLambda = MutableList(count) { 1.0 }
        val fullLoad = MutableList(count) { 0.0 }

        if (includeWotSamples) {
            repeat(5) { idx ->
                times.add(10.0 + idx * 0.1)
                rpms.add(3500.0)
                loads.add(60.0)
                stft.add(1.00)
                ltft.add(1.00)
                reqLambda.add(0.82)
                actLambda.add(0.86)
                fullLoad.add(1.0)
            }
        }
        return mapOf(
            Header.TIME_STAMP_COLUMN_HEADER to times,
            Header.RPM_COLUMN_HEADER to rpms,
            Header.ENGINE_LOAD_HEADER to loads,
            Header.STFT_COLUMN_HEADER to stft,
            Header.LTFT_COLUMN_HEADER to ltft,
            Header.REQUESTED_LAMBDA_HEADER to reqLambda,
            Header.WIDE_BAND_O2_HEADER to actLambda,
            Header.FULL_LOAD_ENRICHMENT_HEADER to fullLoad
        )
    }

    @Test
    fun `analyzes trims, maps cell inspector, preserves WOT banner during reload, and enforces write guards`(@TempDir tmp: File) = runTest {
        val r0Bin = File(tmp, "r0.bin").apply { writeBytes(ByteArray(32)) }
        val r1Bin = File(tmp, "r1.bin").apply { writeBytes(ByteArray(32)) }
        val rkw0 = syntheticRkwTable(
            name = "Rel fuel mass fac inj type corr HO1 Gasoline 0",
            description = "InjSys_RelMCorHom1_MAP Gasoline 0 rl_w(%) vs nmot_w(1/min) = --"
        )
        val rkw1 = syntheticRkwTable(
            name = "Rel fuel mass fac inj type corr HO1 Ethanol 0",
            description = "InjSys_RelMCorHom1_MAP Ethanol 0 rl_w(%) vs nmot_w(1/min) = --"
        )

        val cal = FakeCalibrationRepository(
            CalibrationState(tables = listOf(rkw0, rkw1), binFile = r1Bin, mapSource = r1Bin)
        )
        cal.assignSlot(CalibrationMapSlot.RKW, rkw0)
        cal.revisionBins["car-1" to 0] = r0Bin
        cal.binTables[r0Bin] = listOf(rkw0, rkw1)

        val draftTarget = WriteTarget.ToDraft(
            Draft(carId = "car-1", number = 1, parent = 0, binFile = r1Bin, createdAt = java.time.Instant.EPOCH)
        )
        val writer = FakeBinWriteGateway(draftTarget).apply { changedCellOverride = 1 }
        val settings = FakeCarSettingsRepository(initialFuelTrim = FuelTrimSettings())
        val logsRepo = FakeLogSessionRepository().apply {
            nextFuelTrimOutcome = FuelTrimLogOutcome.Loaded(syntheticMed17Logs(), loadedCount = 1, skipped = emptyList())
        }

        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, writer, settings) { logsRepo })
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "ft-happy")
            val vm = scope.get<FuelTrimViewModel> { parametersOf(ctx) }

            vm.syncToolContext(
                carId = "car-1",
                logSignature = "rev0:ds1",
                logFiles = listOf(File(tmp, "ds1.csv")),
                logRevisions = setOf(0),
                hasLogs = true,
                writeTarget = draftTarget
            )
            advanceUntilIdle()

            val loaded = vm.uiState.value
            assertNotNull(loaded.trimResult)
            assertNotNull(loaded.gridData)
            assertTrue(loaded.canWrite)
            assertEquals(1, loaded.changedCellCount)
            assertEquals(2, loaded.writeTableCount, "both tables of map switch 0 are written")
            assertTrue(loaded.displayedWotExcludedCount > 0, "Expected WOT excluded count > 0")

            // Select cell (1,1) -> mapped CellInspection reflects +8% correction and Keep toggles cleanly
            vm.selectCell(1, 1)
            val insp = vm.uiState.value.inspection
            assertNotNull(insp)
            assertEquals(2500.0, insp.rpm)
            assertEquals(40.0, insp.load)
            assertTrue(insp.newValue > 1.05, "Expected corrected value > 1.05, got ${insp.newValue}")
            assertFalse(insp.kept)

            vm.keepSelectedCell()
            assertTrue(vm.uiState.value.inspection!!.kept)
            assertEquals(1.0, vm.uiState.value.inspection!!.newValue, 1e-6)
            vm.undoKeepSelectedCell()
            assertFalse(vm.uiState.value.inspection!!.kept)

            // Reload stability (#251): displayedWotExcludedCount and selectedCell survive an in-flight reload
            val reloadGate = CompletableDeferred<Unit>()
            logsRepo.suspendGate = reloadGate
            vm.loadFiles(listOf(File(tmp, "ds1.csv")))
            testScheduler.runCurrent()
            assertTrue(vm.uiState.value.showProgress)
            assertTrue(vm.uiState.value.displayedWotExcludedCount > 0, "WOT banner count must stay stable during reload")
            assertEquals(1 to 1, vm.uiState.value.selectedCell)
            reloadGate.complete(Unit)
            advanceUntilIdle()

            // Write guard: refused when a re-read of the BIN is pending
            cal.updateState { it.copy(writeCommit = 2, readCommit = 1) }
            vm.executeBulkApply()
            advanceUntilIdle()
            val refused = vm.uiState.value.writeOutcome
            assertTrue(refused is BinWriteOutcome.Error && refused.message.contains("Waiting for the BIN to re-read"))
            assertEquals(0, writer.writtenBatches.size)

            // The write target moved to another draft before the screen caught up (#288): refused
            cal.updateState { it.copy(writeCommit = 2, readCommit = 2) }
            writer.writeTarget = WriteTarget.ToDraft(draftTarget.draft.copy(number = 2))
            vm.executeBulkApply()
            advanceUntilIdle()
            val stale = vm.uiState.value.writeOutcome
            assertEquals(BinWriteOutcome.Error("The draft changed while the question was open. Nothing was written."), stale)
            assertEquals(0, writer.writtenBatches.size)
            writer.writeTarget = draftTarget

            // The BIN switched underneath the proposal, while the draft target identity stayed the same.
            val originalCalibration = cal.state.value
            withContext(Dispatchers.Unconfined) {
                cal.updateState { it.copy(binFile = r0Bin, mapSource = r0Bin) }
                assertEquals(r1Bin.absolutePath, vm.uiState.value.binFilePath)
                vm.executeBulkApply()
                assertEquals(BinWriteOutcome.Error("The open BIN changed before this write ran. Nothing was written."), vm.uiState.value.writeOutcome)
                assertEquals(0, writer.writtenBatches.size)
            }
            cal.updateState { originalCalibration }
            advanceUntilIdle()
            assertEquals(r1Bin.absolutePath, vm.uiState.value.binFilePath)

            // Once reread catches up, all selected rk_w tables go in one Z-only batch
            vm.executeBulkApply()
            advanceUntilIdle()
            assertEquals(1, writer.writtenBatches.size)
            assertEquals(2, writer.writtenBatches.single().second.size)
            assertEquals(BinWriteOutcome.Success, vm.uiState.value.writeOutcome)
            for ((_, written) in writer.writtenBatches.single().second) {
                assertTrue(written.xAxis.isEmpty(), "Fuel trim write must be Z-only")
                assertTrue(written.yAxis.isEmpty(), "Fuel trim write must be Z-only")
            }
            assertTrue(vm.uiState.value.bulkApplyProgress!!.startsWith("✓ Applied corrections to 2 table(s)"))

            // Per-table failure diagnostics when batch validation fails
            writer.failingTableNames += "Rel fuel mass fac inj type corr HO1 Ethanol 0"
            vm.executeBulkApply()
            advanceUntilIdle()
            val errProgress = vm.uiState.value.bulkApplyProgress!!
            assertTrue(errProgress.contains("0 succeeded, 1 failed"), "Expected atomic rollback report, got: $errProgress")
            assertTrue(errProgress.contains("Out of range on Rel fuel mass fac inj type corr HO1 Ethanol 0"))

            vm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `the picked map switch stays through a BIN re-read and a new draft`(@TempDir tmp: File) = runTest {
        val r0Bin = File(tmp, "r0.bin").apply { writeBytes(ByteArray(32)) }
        val r1Bin = File(tmp, "r1.bin").apply { writeBytes(ByteArray(32)) }
        val tables = listOf(
            syntheticRkwTable("Rel fuel mass fac inj type corr HO1 Gasoline 0", "InjSys_RelMCorHom1_MAP Gasoline 0 rl_w(%) vs nmot_w(1/min) = --"),
            syntheticRkwTable("Rel fuel mass fac inj type corr HO1 Gasoline 1", "InjSys_RelMCorHom1_MAP Gasoline 1 rl_w(%) vs nmot_w(1/min) = --"),
        )
        val cal = FakeCalibrationRepository(CalibrationState(tables = tables, binFile = r0Bin, mapSource = r0Bin))
        cal.assignSlot(CalibrationMapSlot.RKW, tables.first())
        cal.revisionBins["car-1" to 0] = r0Bin
        cal.binTables[r0Bin] = tables
        val writer = FakeBinWriteGateway(WriteTarget.ToDraft(Draft("car-1", 1, 0, r1Bin, java.time.Instant.EPOCH)))
        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, writer, FakeCarSettingsRepository()) { FakeLogSessionRepository() })
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "ft-switch")
            val vm = scope.get<FuelTrimViewModel> { parametersOf(ctx) }
            advanceUntilIdle()
            vm.selectMapSwitch(1)
            advanceUntilIdle()
            assertEquals(1, vm.uiState.value.selectedSwitch)

            // While a BIN is read again there are no tables; a new draft is another file.
            cal.updateState { it.copy(tables = emptyList()) }
            advanceUntilIdle()
            cal.updateState { it.copy(tables = tables, binFile = r1Bin, mapSource = r1Bin) }
            advanceUntilIdle()

            assertEquals(1, vm.uiState.value.selectedSwitch)
            vm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `filtering the log rows to a map switch moves the write to that switch`(@TempDir tmp: File) = runTest {
        val r1Bin = File(tmp, "r1.bin").apply { writeBytes(ByteArray(32)) }
        val tables = listOf(
            syntheticRkwTable("Rel fuel mass fac inj type corr HO1 Gasoline 0", "InjSys_RelMCorHom1_MAP Gasoline 0 rl_w(%) vs nmot_w(1/min) = --"),
            syntheticRkwTable("Rel fuel mass fac inj type corr HO1 Gasoline 1", "InjSys_RelMCorHom1_MAP Gasoline 1 rl_w(%) vs nmot_w(1/min) = --"),
        )
        val cal = FakeCalibrationRepository(CalibrationState(tables = tables, binFile = r1Bin, mapSource = r1Bin))
        cal.assignSlot(CalibrationMapSlot.RKW, tables.first())
        cal.revisionBins["car-1" to 0] = r1Bin
        cal.binTables[r1Bin] = tables
        val target = WriteTarget.ToDraft(Draft("car-1", 1, 0, r1Bin, java.time.Instant.EPOCH))
        // 20 of the 25 rows ran on switch 0, the last 5 on switch 1.
        val logs = syntheticMed17Logs() + (Header.MAP_SWITCH_HEADER to List(25) { if (it < 20) 0.0 else 1.0 })
        val logsRepo = FakeLogSessionRepository().apply {
            nextFuelTrimOutcome = FuelTrimLogOutcome.Loaded(logs, loadedCount = 1, skipped = emptyList())
        }
        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, FakeBinWriteGateway(target), FakeCarSettingsRepository()) { logsRepo })
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "ft-filter")
            val vm = scope.get<FuelTrimViewModel> { parametersOf(ctx) }
            vm.syncToolContext("car-1", "rev0:ds1", listOf(File(tmp, "ds1.csv")), setOf(0), hasLogs = true, writeTarget = target)
            advanceUntilIdle()
            assertEquals(0, vm.uiState.value.selectedSwitch, "it starts on the switch the log mostly ran on")
            vm.selectMapSwitch(0)

            vm.selectMapSwitchFilter(1)
            advanceUntilIdle()

            assertEquals(1, vm.uiState.value.selectedSwitch)
            vm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `a loaded log is never shown with the map switch of the one before it`(@TempDir tmp: File) = runTest {
        val r1Bin = File(tmp, "r1.bin").apply { writeBytes(ByteArray(32)) }
        val tables = listOf(
            syntheticRkwTable("Rel fuel mass fac inj type corr HO1 Gasoline 0", "InjSys_RelMCorHom1_MAP Gasoline 0 rl_w(%) vs nmot_w(1/min) = --"),
            syntheticRkwTable("Rel fuel mass fac inj type corr HO1 Gasoline 1", "InjSys_RelMCorHom1_MAP Gasoline 1 rl_w(%) vs nmot_w(1/min) = --"),
        )
        val cal = FakeCalibrationRepository(CalibrationState(tables = tables, binFile = r1Bin, mapSource = r1Bin))
        cal.assignSlot(CalibrationMapSlot.RKW, tables.first())
        cal.revisionBins["car-1" to 0] = r1Bin
        cal.binTables[r1Bin] = tables
        val target = WriteTarget.ToDraft(Draft("car-1", 1, 0, r1Bin, java.time.Instant.EPOCH))
        fun logOnSwitch(index: Double) = FuelTrimLogOutcome.Loaded(
            syntheticMed17Logs() + (Header.MAP_SWITCH_HEADER to List(25) { index }), loadedCount = 1, skipped = emptyList()
        )
        val logsRepo = FakeLogSessionRepository().apply { nextFuelTrimOutcome = logOnSwitch(0.0) }
        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, FakeBinWriteGateway(target), FakeCarSettingsRepository()) { logsRepo })
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "ft-switch-with-log")
            val vm = scope.get<FuelTrimViewModel> { parametersOf(ctx) }
            vm.syncToolContext("car-1", "a", listOf(File(tmp, "a.csv")), setOf(0), hasLogs = true, writeTarget = target)
            advanceUntilIdle()
            assertEquals(0, vm.uiState.value.selectedSwitch, "premise: the first log ran on switch 0")

            // Every state the page could draw, not only the last one.
            val shown = mutableListOf<FuelTrimUiState>()
            val watching = launch(Dispatchers.Unconfined) { vm.uiState.collect { shown += it } }
            logsRepo.nextFuelTrimOutcome = logOnSwitch(1.0)
            vm.syncToolContext("car-1", "b", listOf(File(tmp, "b.csv")), setOf(0), hasLogs = true, writeTarget = target)
            advanceUntilIdle()
            watching.cancel()

            val withSecondLog = shown.filter { it.mapSwitchDetection?.index == 1 }
            assertTrue(withSecondLog.isNotEmpty(), "premise: the second log was shown")
            assertEquals(listOf(1), withSecondLog.map { it.selectedSwitch }.distinct(), "map switch shown with the second log")
            vm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `typing in a filter while a log is published does not keep the tables of the switch before it`(@TempDir tmp: File) = runTest {
        val r1Bin = File(tmp, "r1.bin").apply { writeBytes(ByteArray(32)) }
        val tables = listOf(
            syntheticRkwTable("Rel fuel mass fac inj type corr HO1 Gasoline 0", "InjSys_RelMCorHom1_MAP Gasoline 0 rl_w(%) vs nmot_w(1/min) = --"),
            syntheticRkwTable("Rel fuel mass fac inj type corr HO1 Gasoline 1", "InjSys_RelMCorHom1_MAP Gasoline 1 rl_w(%) vs nmot_w(1/min) = --"),
        )
        val cal = FakeCalibrationRepository(CalibrationState(tables = tables, binFile = r1Bin, mapSource = r1Bin))
        cal.assignSlot(CalibrationMapSlot.RKW, tables.first())
        cal.revisionBins["car-1" to 0] = r1Bin
        cal.binTables[r1Bin] = tables
        val target = WriteTarget.ToDraft(Draft("car-1", 1, 0, r1Bin, java.time.Instant.EPOCH))
        fun logOnSwitch(index: Double) = FuelTrimLogOutcome.Loaded(
            syntheticMed17Logs() + (Header.MAP_SWITCH_HEADER to List(25) { index }), loadedCount = 1, skipped = emptyList()
        )
        val firstLog = logOnSwitch(0.0)
        val logsRepo = FakeLogSessionRepository().apply { nextFuelTrimOutcome = firstLog }
        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, FakeBinWriteGateway(target), FakeCarSettingsRepository()) { logsRepo })
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "ft-typing-while-publishing")
            val vm = scope.get<FuelTrimViewModel> { parametersOf(ctx) }
            vm.syncToolContext("car-1", "a", listOf(File(tmp, "a.csv")), setOf(0), hasLogs = true, writeTarget = target)
            advanceUntilIdle()
            assertEquals(0, vm.uiState.value.selectedSwitch, "premise: the first log ran on switch 0")

            assertEquals(setOf(tables[0].first.tableName), vm.uiState.value.selectedTables, "premise: only switch 0's table is written")

            // The user types in a filter while the page works out what the second log changes.
            var typed = false
            cal.beforeReadTablesFromBin = {
                if (!typed && vm.uiState.value.selectedSwitch == 0 && logsRepo.nextFuelTrimOutcome != firstLog) {
                    typed = true
                    vm.updateTrimThresholdText("4")
                }
            }
            logsRepo.nextFuelTrimOutcome = logOnSwitch(1.0)
            vm.syncToolContext("car-1", "b", listOf(File(tmp, "b.csv")), setOf(0), hasLogs = true, writeTarget = target)
            advanceUntilIdle()

            assertTrue(typed, "premise: the filter was typed while the result was published")
            assertEquals("4", vm.uiState.value.trimThresholdText, "premise: the page kept what the user typed")
            assertEquals(1, vm.uiState.value.selectedSwitch)
            assertEquals(setOf(tables[1].first.tableName), vm.uiState.value.selectedTables, "tables written for a log on switch 1")
            vm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `a log read that throws is shown, keeps the selected cell and offers no write`(@TempDir tmp: File) = runTest {
        val r1Bin = File(tmp, "r1.bin").apply { writeBytes(ByteArray(32)) }
        val rkw = syntheticRkwTable(
            name = "Rel fuel mass fac inj type corr HO1",
            description = "InjSys_RelMCorHom1_MAP rl_w(%) vs nmot_w(1/min) = --"
        )
        val cal = FakeCalibrationRepository(CalibrationState(tables = listOf(rkw), binFile = r1Bin, mapSource = r1Bin))
        cal.assignSlot(CalibrationMapSlot.RKW, rkw)
        cal.revisionBins["car-1" to 0] = r1Bin
        cal.binTables[r1Bin] = listOf(rkw)
        val draftTarget = WriteTarget.ToDraft(
            Draft(carId = "car-1", number = 1, parent = 0, binFile = r1Bin, createdAt = java.time.Instant.EPOCH)
        )
        val logsRepo = FakeLogSessionRepository().apply {
            nextFuelTrimOutcome = FuelTrimLogOutcome.Loaded(syntheticMed17Logs(), loadedCount = 1, skipped = emptyList())
        }
        val koinApp = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(
                    TestDispatcherProvider(StandardTestDispatcher(testScheduler)),
                    cal, FakeBinWriteGateway(draftTarget), FakeCarSettingsRepository()
                ) { logsRepo }
            )
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "ft-failing-read")
            val vm = scope.get<FuelTrimViewModel> { parametersOf(ctx) }
            vm.syncToolContext("car-1", "a", listOf(File(tmp, "ds1.csv")), setOf(0), true, draftTarget)
            advanceUntilIdle()
            vm.selectCell(1, 1)

            logsRepo.fuelTrimLoadError = java.io.IOException("ds1.csv is gone")
            vm.loadFiles(listOf(File(tmp, "ds1.csv")))
            advanceUntilIdle()

            val failed = vm.uiState.value
            assertEquals("Error: ds1.csv is gone", failed.logStatus)
            assertFalse(failed.showProgress)
            assertFalse(failed.canWrite)
            assertEquals(1 to 1, failed.selectedCell)
            vm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `logs of revisions with the same fueling maps correct the base revision's table`(@TempDir tmp: File) = runTest {
        val r0Bin = File(tmp, "r0.bin").apply { writeBytes(ByteArray(32)) }
        val r2Bin = File(tmp, "r2.bin").apply { writeBytes(ByteArray(32)) }
        val r3Bin = File(tmp, "r3.bin").apply { writeBytes(ByteArray(32)) }
        val (definition, inDraft) = syntheticRkwTable(
            name = "Rel fuel mass fac inj type corr HO1",
            description = "InjSys_RelMCorHom1_MAP rl_w(%) vs nmot_w(1/min) = --"
        )
        fun holding(value: Double) = definition to Map3d(inDraft.xAxis, inDraft.yAxis, Array(3) { Array(3) { value } })
        val cal = FakeCalibrationRepository(
            CalibrationState(tables = listOf(definition to inDraft), binFile = r3Bin, mapSource = r3Bin)
        )
        cal.assignSlot(CalibrationMapSlot.RKW, definition to inDraft)
        cal.revisionBins["car-1" to 0] = r0Bin
        cal.revisionBins["car-1" to 2] = r2Bin
        cal.binTables[r0Bin] = listOf(holding(0.5))
        cal.binTables[r2Bin] = listOf(holding(0.9))
        val draftTarget = WriteTarget.ToDraft(
            Draft(carId = "car-1", number = 3, parent = 2, binFile = r3Bin, createdAt = java.time.Instant.EPOCH)
        )
        val writer = FakeBinWriteGateway(draftTarget)
        val logsRepo = FakeLogSessionRepository().apply {
            nextFuelTrimOutcome = FuelTrimLogOutcome.Loaded(syntheticMed17Logs(false), loadedCount = 1, skipped = emptyList())
        }
        val koinApp = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(
                    TestDispatcherProvider(StandardTestDispatcher(testScheduler)),
                    cal, writer, FakeCarSettingsRepository()
                ) { logsRepo }
            )
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "ft-same-fuel")
            val vm = scope.get<FuelTrimViewModel> { parametersOf(ctx) }
            vm.syncToolContext(
                "car-1", "a", listOf(File(tmp, "ds1.csv")), setOf(0), true, draftTarget,
                sameFuelRevisions = setOf(0, 2),
            )
            advanceUntilIdle()

            assertNull(vm.uiState.value.baseProblem)
            assertEquals("Rev. 2", vm.uiState.value.baseLabel)
            vm.executeBulkApply()
            advanceUntilIdle()
            // +8 % trim on Rev. 2's 0.9, not on Rev. 0's 0.5
            val written = writer.writtenBatches.single().second.single().second
            assertEquals(0.972, written.zAxis[1][1], 1e-9)
            vm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `invalid settings input reports Settings error and keeps previous valid settings`() = runTest {
        val settings = FakeCarSettingsRepository(initialFuelTrim = FuelTrimSettings(trimThresholdPercent = 3.0))
        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), settings = settings))
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "ft-settings")
            val vm = scope.get<FuelTrimViewModel> { parametersOf(ctx) }

            vm.updateTrimThresholdText("not-a-number")
            assertFalse(vm.applySettingsFromInputs())
            assertTrue(vm.uiState.value.logStatus!!.startsWith("Settings error:"))
            assertEquals(3.0, settings.loadFuelTrimSettings().trimThresholdPercent)

            vm.updateTrimThresholdText("4.5")
            assertTrue(vm.applySettingsFromInputs())
            assertNull(vm.uiState.value.settingsError)
            assertEquals(4.5, settings.loadFuelTrimSettings().trimThresholdPercent)

            vm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `refusal without an open draft does not name a nonexistent draft`(@TempDir tmp: File) = runTest {
        val r1Bin = File(tmp, "r1.bin").apply { writeBytes(ByteArray(32)) }
        val rkw0 = syntheticRkwTable(
            name = "Rel fuel mass fac inj type corr HO1 Gasoline 0",
            description = "InjSys_RelMCorHom1_MAP Gasoline 0 rl_w(%) vs nmot_w(1/min) = --"
        )
        val cal = FakeCalibrationRepository(
            CalibrationState(tables = listOf(rkw0), binFile = r1Bin, mapSource = r1Bin)
        ).apply { assignSlot(CalibrationMapSlot.RKW, rkw0) }
        val newDraftTarget = WriteTarget.ToNewDraft(carId = "car-1", number = 2, parent = 1)
        val writer = FakeBinWriteGateway(newDraftTarget)
        val logsRepo = FakeLogSessionRepository().apply {
            nextFuelTrimOutcome = FuelTrimLogOutcome.Loaded(syntheticMed17Logs(), loadedCount = 1, skipped = emptyList())
        }
        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, writer) { logsRepo })
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "ft-no-draft-refusal")
            val vm = scope.get<FuelTrimViewModel> { parametersOf(ctx) }

            // No draft open yet: viewing Rev. 1 (next write would create Rev. 2 from Rev. 1), logs taken on Rev. 0
            vm.syncToolContext(
                carId = "car-1",
                logSignature = "rev0:ds1",
                logFiles = listOf(File(tmp, "ds1.csv")),
                logRevisions = setOf(0),
                hasLogs = true,
                writeTarget = newDraftTarget
            )
            advanceUntilIdle()

            val problem = assertNotNull(vm.uiState.value.baseProblem)
            assertTrue("Rev. 0" in problem, problem)
            assertTrue("next draft would start from Rev. 1" in problem, problem)
            assertFalse("Rev. 2" in problem, "Must not name nonexistent draft Rev. 2: $problem")
            assertFalse(vm.uiState.value.canWrite)

            // Contrast: when draft Rev. 2 IS actually open, the refusal still names the open draft Rev. 2
            val openDraftTarget = WriteTarget.ToDraft(
                Draft(carId = "car-1", number = 2, parent = 1, binFile = r1Bin, createdAt = java.time.Instant.EPOCH)
            )
            vm.syncToolContext(
                carId = "car-1",
                logSignature = "rev0:ds1",
                logFiles = listOf(File(tmp, "ds1.csv")),
                logRevisions = setOf(0),
                hasLogs = true,
                writeTarget = openDraftTarget
            )
            advanceUntilIdle()

            val openProblem = assertNotNull(vm.uiState.value.baseProblem)
            assertTrue("the draft Rev. 2 starts from Rev. 1" in openProblem, openProblem)

            vm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }
}
