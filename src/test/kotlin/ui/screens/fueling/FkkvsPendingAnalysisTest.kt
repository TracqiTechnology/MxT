package ui.screens.fueling

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import data.model.EcuPlatform
import data.project.CarContext
import data.project.draft.Draft
import data.project.draft.WriteTarget
import di.CarScopeOwner
import di.FakeBinWriteGateway
import di.FakeCalibrationRepository
import di.FakeLogSessionRepository
import di.MxTKoin
import di.TestDispatcherProvider
import di.fakeMxTModule
import domain.math.map.Map3d
import domain.model.fkkvs.FkkvsAnalysisResult
import domain.port.CalibrationRepository
import domain.port.CalibrationState
import domain.port.LogSessionRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import org.koin.dsl.module
import support.TestCarFixture
import support.runDesktopComposeUiTest
import ui.theme.MxTTheme
import java.io.File
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The FKKVS result is read from the logs in the background: what is shown, edited and written meanwhile. */
@OptIn(ExperimentalTestApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class FkkvsPendingAnalysisTest {

    private val definition = di.fakeTableDef("FKKVS", "Fuel supply linearization", "-", rows = 2, cols = 2, zAddress = 0x100)
        .let { it.copy(zAxis = it.zAxis.copy(equation = "0.000030517578125 * X")) }

    private fun table(topLeft: Double) =
        Map3d(arrayOf(1.0, 2.0), arrayOf(1000.0, 2000.0), arrayOf(arrayOf(topLeft, 1.0), arrayOf(1.0, 1.0)))

    private fun proposal(topLeft: Double) = FkkvsAnalysisResult(
        tiAxisMs = doubleArrayOf(1.0, 2.0),
        rpmAxis = doubleArrayOf(1000.0, 2000.0),
        baseFkkvs = table(1.0),
        proposedFkkvs = table(topLeft),
        avgTrimPctGrid = arrayOf(doubleArrayOf(5.0, 0.0), doubleArrayOf(0.0, 0.0)),
        sampleCounts = arrayOf(intArrayOf(12, 0), intArrayOf(0, 0)),
        totalSamples = 12,
        usedSamples = 12,
        modifiedCells = 1,
        warnings = emptyList(),
    )

    private fun calibration(bin: File) = FakeCalibrationRepository(
        CalibrationState(tables = listOf(definition to table(1.0)), binFile = bin, mapSource = bin),
    )

    private fun withViewModel(
        dir: File,
        body: TestScope.(FuelingViewModel, FakeLogSessionRepository, FakeBinWriteGateway) -> Unit,
    ) = runTest {
        val bin = File(dir, "stock.bin").apply { writeBytes(ByteArray(256)) }
        val logs = FakeLogSessionRepository()
        val writer = FakeBinWriteGateway(
            WriteTarget.ToDraft(Draft(carId = "car", number = 1, parent = 0, binFile = bin, createdAt = Instant.EPOCH)),
        )
        val koin = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), calibration(bin), writer) { logs }),
        )
        try {
            val context = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koin.koin, context, "fkkvs-pending")
            val vm = scope.get<FuelingViewModel> { parametersOf(context) }
            body(vm, logs, writer)
            vm.close()
            scope.close()
        } finally {
            koin.close()
        }
    }

    private fun FuelingViewModel.writeAndConfirm() {
        requestFkkvsWrite()
        assertNotNull(uiState.value.pendingWrite, "no write was offered")
        confirmWrite()
    }

    @Test
    fun `while the logs are being read nothing is edited or written, and the result that arrives is`(@TempDir dir: File) =
        withViewModel(dir) { vm, logs, writer ->
            val gate = CompletableDeferred<Unit>()
            logs.suspendGate = gate
            logs.nextFkkvsResult = proposal(1.05)
            vm.refreshFkkvsAnalysis(listOf(File(dir, "cl.csv")))
            runCurrent()

            assertNotNull(vm.pasteFkkvs(table(1.12)), "a paste was taken although the result would replace it")
            vm.editFkkvs(table(1.12))
            assertNull(vm.uiState.value.editedFkkvs)
            vm.requestFkkvsWrite()
            assertNull(vm.uiState.value.pendingWrite)

            gate.complete(Unit)
            advanceUntilIdle()
            vm.writeAndConfirm()
            assertEquals(1.05, writer.writtenSingles.single().second.zAxis[0][0])
        }

    @Test
    fun `a new setting withdraws the earlier proposal and the confirmation open for it`(@TempDir dir: File) =
        withViewModel(dir) { vm, logs, writer ->
            logs.nextFkkvsResult = proposal(1.05)
            vm.refreshFkkvsAnalysis(listOf(File(dir, "cl.csv")))
            advanceUntilIdle()
            vm.requestFkkvsWrite()
            assertNotNull(vm.uiState.value.pendingWrite)

            val gate = CompletableDeferred<Unit>()
            logs.suspendGate = gate
            logs.nextFkkvsResult = proposal(1.02)
            vm.updateFkkvsDamping("0.5")
            runCurrent()

            assertNull(vm.uiState.value.pendingWrite)
            vm.confirmWrite()
            vm.requestFkkvsWrite()
            assertNull(vm.uiState.value.pendingWrite)
            assertEquals(0, writer.writtenSingles.size)

            gate.complete(Unit)
            advanceUntilIdle()
            vm.writeAndConfirm()
            assertEquals(1.02, writer.writtenSingles.single().second.zAxis[0][0])
        }

    @Test
    fun `an edit stays when the view reads the same logs again`(@TempDir dir: File) =
        withViewModel(dir) { vm, logs, writer ->
            val log = File(dir, "cl.csv").apply { writeText("first") }
            logs.nextFkkvsResult = proposal(1.05)
            vm.refreshFkkvsAnalysis(listOf(log))
            advanceUntilIdle()
            assertNull(vm.pasteFkkvs(table(1.12)))

            vm.refreshFkkvsAnalysis(listOf(log))
            advanceUntilIdle()
            vm.writeAndConfirm()
            assertEquals(1.12, writer.writtenSingles.single().second.zAxis[0][0])

            // The same file with other content is other input: the edit was made on the old result.
            log.writeText("second, longer")
            vm.refreshFkkvsAnalysis(listOf(log))
            advanceUntilIdle()
            assertNull(vm.uiState.value.editedFkkvs)
            assertEquals(2, logs.fkkvsAnalyzeCalls)
        }

    @Test
    fun `without logs an edit made by hand stays when the view is opened again`(@TempDir dir: File) =
        withViewModel(dir) { vm, _, writer ->
            vm.refreshFkkvsAnalysis(emptyList())
            assertNull(vm.pasteFkkvs(table(1.12)))
            vm.refreshFkkvsAnalysis(emptyList())
            vm.writeAndConfirm()
            assertEquals(1.12, writer.writtenSingles.single().second.zAxis[0][0])
        }

    @Test
    fun `the FKKVS view retains its write button while the result is pending`(@TempDir dir: File) {
        val bin = File(dir, "stock.bin").apply { writeBytes(ByteArray(256)) }
        val gate = CompletableDeferred<Unit>()
        val logs = FakeLogSessionRepository().apply {
            suspendGate = gate
            nextFkkvsResult = proposal(1.05)
        }
        TestCarFixture(
            root = File(dir, "store"),
            dispatchers = TestDispatcherProvider(Dispatchers.Unconfined),
            extraModules = listOf(
                module {
                    single<CalibrationRepository> { calibration(bin) }
                    scope<CarScopeOwner> { scoped<LogSessionRepository> { logs } }
                },
            ),
        ).use { fixture ->
            fixture.openCar(family = EcuPlatform.ME7, bin = bin, openDraft = true)
            replay.CarLogs.open(listOf(File("example/me7/logs/me7/log_typical_20200825_141742.csv")), fixture = fixture)
            runDesktopComposeUiTest(width = 1100, height = 800) {
                setContent { fixture.ProvideKoin { MxTTheme(darkTheme = true) { FuelingScreen() } } }
                onNodeWithTag("fueling-tab-fkkvs").performClick()
                waitForIdle()

                onNodeWithTag("fkkvs-original-cell-0-0").assertExists()
                onNodeWithTag("fkkvs-calculated-cell-0-0").assertDoesNotExist()
                val write = onNode(hasText("Write FKKVS to Rev. 1") and hasClickAction())
                write.assertIsEnabled().performClick()
                onNodeWithTag("write-confirm-yes").assertDoesNotExist()

                runOnIdle { gate.complete(Unit) }
                waitForIdle()

                onNode(hasTestTag("fkkvs-calculated-cell-0-0") and hasAnyDescendant(hasText("1.05")), useUnmergedTree = true)
                    .assertExists()
                write.assertIsEnabled().performClick()
                onNodeWithTag("write-confirm-yes").assertExists()
            }
        }
    }
}
