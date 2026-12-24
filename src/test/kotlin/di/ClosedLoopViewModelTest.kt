package di

import data.contract.Me7LogFileContract.Header
import data.model.EcuPlatform
import data.project.CarContext
import data.project.draft.Draft
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import domain.port.ClosedLoopFilterSettings
import domain.port.ClosedLoopLogOutcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import ui.screens.closedloop.ClosedLoopViewModel
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pure fake-backed unit tests for [ClosedLoopViewModel] — zero disk I/O, zero `java.util.prefs`,
 * zero `BinParser`/`ClosedLoopLogParser` singletons, deterministic virtual time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ClosedLoopViewModelTest {

    private fun syntheticMlhfm(): Pair<data.parser.xdf.TableDefinition, Map3d> {
        val voltages = Array(16) { i -> 0.5 + i * 0.25 }
        val z = Array(16) { i -> arrayOf(10.0 + i * 25.0) }
        val def = fakeTableDef("MLHFM", "MAF Transfer Function", "kg/h", rows = 16, cols = 1)
        return def to Map3d(emptyArray(), voltages, z)
    }

    private fun syntheticClosedLoopLogs(sampleCount: Int = 80): Map<Header, List<Double>> {
        val timestamps = List(sampleCount) { it * 0.1 }
        val voltages = List(sampleCount) { i -> 1.0 + (i % 8) * 0.25 }
        val rpms = List(sampleCount) { 2500.0 }
        val tps = List(sampleCount) { 25.0 }
        val stft = List(sampleCount) { 1.06 }
        val ltft = List(sampleCount) { 1.02 }
        val lambdaActive = List(sampleCount) { 1.0 }
        return mapOf(
            Header.TIME_STAMP_COLUMN_HEADER to timestamps,
            Header.MAF_VOLTAGE_HEADER to voltages,
            Header.RPM_COLUMN_HEADER to rpms,
            Header.THROTTLE_PLATE_ANGLE_HEADER to tps,
            Header.STFT_COLUMN_HEADER to stft,
            Header.LTFT_COLUMN_HEADER to ltft,
            Header.LAMBDA_CONTROL_ACTIVE_HEADER to lambdaActive
        )
    }

    @Test
    fun `loads logs, computes MLHFM correction, fits polynomial, and writes through BinWriteGateway`(@TempDir tmp: File) = runTest {
        val bin = File(tmp, "r1.bin").apply { writeBytes(ByteArray(16)) }
        val mlhfm = syntheticMlhfm()
        val cal = FakeCalibrationRepository(CalibrationState(tables = listOf(mlhfm), binFile = bin, mapSource = bin))
        cal.assignSlot(CalibrationMapSlot.MLHFM, mlhfm)
        val writer = FakeBinWriteGateway(
            WriteTarget.ToDraft(Draft(carId = "car-1", number = 1, parent = 0, binFile = bin, createdAt = java.time.Instant.EPOCH))
        )
        val settings = FakeCarSettingsRepository(ClosedLoopFilterSettings(minThrottleAngle = 5.0, minRpm = 1000.0, maxDerivative = 50.0))
        val logsRepo = FakeLogSessionRepository().apply {
            nextClosedLoopOutcome = ClosedLoopLogOutcome.Loaded(syntheticClosedLoopLogs())
        }

        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, writer, settings) { logsRepo })
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "cl-happy")
            val vm = scope.get<ClosedLoopViewModel> { parametersOf(ctx) }

            assertTrue(vm.uiState.value.hasMap)
            assertTrue(vm.uiState.value.canWrite)
            assertFalse(vm.uiState.value.isTabEnabled(1))

            vm.onToolLogsChanged(signature = "rev0:log1", files = listOf(File(tmp, "log.csv")), label = "Rev. 0", hasLogs = true)
            advanceUntilIdle()

            val state = vm.uiState.value
            assertTrue(state.hasLogs)
            assertNotNull(state.correction, "Expected computed closed-loop correction")
            assertTrue(state.isTabEnabled(1))
            assertTrue(state.isTabEnabled(2))
            assertTrue(state.derivativePlot.includedPoints.isNotEmpty())

            // Invalid degree surfaces fitError without throwing
            vm.fitPolynomial("not-a-number", enforceMonotone = false)
            assertNotNull(vm.uiState.value.fitError)

            // Valid degree clears fitError and computes polynomial fit
            vm.fitPolynomial("5", enforceMonotone = true)
            assertNull(vm.uiState.value.fitError)
            assertTrue(vm.uiState.value.correction!!.fitMlhfm.yAxis.isNotEmpty())

            // Write routes strictly through FakeBinWriteGateway
            val outcome = vm.writeMlhfmToDraft()
            assertEquals(BinWriteOutcome.Success, outcome)
            assertEquals(1, writer.writtenSingles.size)
            assertEquals("MLHFM", writer.writtenSingles.single().first.tableName)

            vm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `MED9 platform disables MLHFM workflow and clears logs`() = runTest {
        val mlhfm = syntheticMlhfm()
        val cal = FakeCalibrationRepository(CalibrationState(tables = listOf(mlhfm)))
        cal.assignSlot(CalibrationMapSlot.MLHFM, mlhfm)
        val logsRepo = FakeLogSessionRepository()

        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, logsFactory = { logsRepo }))
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.MED9)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "cl-med9")
            val vm = scope.get<ClosedLoopViewModel> { parametersOf(ctx) }

            assertFalse(vm.uiState.value.hasMlhfmCapability)
            assertFalse(vm.uiState.value.hasMap)

            vm.onToolLogsChanged("rev0:log1", listOf(File("a.csv")), "Rev. 0", hasLogs = true)
            advanceUntilIdle()
            assertEquals(0, logsRepo.closedLoopLoadCalls)
            assertEquals(1, logsRepo.closedLoopClearCalls)

            vm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `closing CarScope mid-parse cancels in-flight log load cleanly`() = runTest {
        val mlhfm = syntheticMlhfm()
        val cal = FakeCalibrationRepository(CalibrationState(tables = listOf(mlhfm)))
        cal.assignSlot(CalibrationMapSlot.MLHFM, mlhfm)
        val gate = CompletableDeferred<Unit>()
        val logsRepo = FakeLogSessionRepository().apply {
            suspendGate = gate
            nextClosedLoopOutcome = ClosedLoopLogOutcome.Loaded(syntheticClosedLoopLogs())
        }

        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, logsFactory = { logsRepo }))
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "cl-cancel")
            val vm = scope.get<ClosedLoopViewModel> { parametersOf(ctx) }

            vm.onToolLogsChanged("rev0:log1", listOf(File("slow.csv")), "Rev. 0", hasLogs = true)
            testScheduler.runCurrent()
            assertEquals(1, logsRepo.closedLoopLoadCalls)

            // Simulate user switching cars while parse is still suspended on gate
            scope.close()
            gate.complete(Unit)
            advanceUntilIdle()

            assertNull(vm.uiState.value.correction, "Cancelled load must never populate correction after CarScope close")
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `post-write BIN re-read of MLHFM keeps Correction tab mounted without transient null flicker`(@TempDir tmp: File) = runTest {
        val bin = File(tmp, "r1.bin").apply { writeBytes(ByteArray(16)) }
        val (def, map1) = syntheticMlhfm()
        val cal = FakeCalibrationRepository(CalibrationState(tables = listOf(def to map1), binFile = bin, mapSource = bin))
        cal.assignSlot(CalibrationMapSlot.MLHFM, def to map1)
        val settings = FakeCarSettingsRepository(ClosedLoopFilterSettings(minThrottleAngle = 5.0, minRpm = 1000.0, maxDerivative = 50.0))
        val logsRepo = FakeLogSessionRepository().apply {
            nextClosedLoopOutcome = ClosedLoopLogOutcome.Loaded(syntheticClosedLoopLogs())
        }

        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, settings = settings) { logsRepo })
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "cl-reread")
            val vm = scope.get<ClosedLoopViewModel> { parametersOf(ctx) }

            vm.onToolLogsChanged(signature = "rev0:log1", files = listOf(File(tmp, "log.csv")), label = "Rev. 0", hasLogs = true)
            advanceUntilIdle()
            val beforeReread = assertNotNull(vm.uiState.value.correction)

            // Record every emitted correction value across the post-write BIN re-read
            val observedCorrections = mutableListOf<Any?>()
            val observerJob = backgroundScope.launch(Dispatchers.Unconfined) {
                vm.uiState.collect { observedCorrections += it.correction }
            }

            // Simulate BinParser publishing the freshly-written MLHFM after a write
            val updatedZ = Array(map1.zAxis.size) { i -> arrayOf(map1.zAxis[i][0] * 1.04) }
            val map2 = Map3d(map1.xAxis, map1.yAxis, updatedZ)
            cal.assignSlot(CalibrationMapSlot.MLHFM, def to map2)
            cal.updateState { it.copy(tables = listOf(def to map2), readCommit = it.readCommit + 1) }

            advanceUntilIdle()
            observerJob.cancel()

            assertTrue(
                observedCorrections.none { it == null },
                "Post-write MLHFM re-read must never transiently emit correction=null (saw ${observedCorrections.size} emissions)"
            )
            val afterReread = assertNotNull(vm.uiState.value.correction)
            assertTrue(
                afterReread.correctedMlhfm.zAxis[4][0] != beforeReread.correctedMlhfm.zAxis[4][0],
                "Recomputed correction should reflect the updated BIN MLHFM values"
            )

            vm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }
}
