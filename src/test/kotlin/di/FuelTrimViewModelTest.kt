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
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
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
            assertEquals("Write 1 cell to Rev. 1 draft", loaded.writeLabelText)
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

            // Single-table Z-only write guard: refused when reread is pending
            vm.requestSingleWrite()
            assertNotNull(vm.uiState.value.pendingWrite)
            cal.updateState { it.copy(writeCommit = 2, readCommit = 1) }
            val refused = vm.confirmSingleWrite()
            assertTrue(refused is BinWriteOutcome.Error && refused.message.contains("Waiting for the BIN to re-read"))
            assertEquals(0, writer.writtenSingles.size)

            // Once reread catches up, single-table Z-only write commits cleanly with empty axes
            cal.updateState { it.copy(writeCommit = 2, readCommit = 2) }
            vm.requestSingleWrite()
            val ok = vm.confirmSingleWrite()
            assertEquals(BinWriteOutcome.Success, ok)
            assertEquals(1, writer.writtenSingles.size)
            assertTrue(writer.writtenSingles.single().second.xAxis.isEmpty(), "Fuel trim write must be Z-only")
            assertTrue(writer.writtenSingles.single().second.yAxis.isEmpty(), "Fuel trim write must be Z-only")

            // Atomic bulk apply writes all selected rk_w tables in 1 batch
            vm.executeBulkApply()
            advanceUntilIdle()
            assertEquals(1, writer.writtenBatches.size)
            assertEquals(2, writer.writtenBatches.single().second.size)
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
}
