package di

import data.logs.LogKind
import data.model.EcuPlatform
import data.project.CarContext
import domain.model.simulator.checks.CheckId
import domain.model.simulator.checks.CheckResult
import domain.model.simulator.checks.ConditionCase
import domain.model.simulator.checks.ConditionChecks
import domain.model.simulator.checks.ConditionChecksGateway
import domain.port.DispatcherProvider
import domain.port.ProjectWorkspaceState
import domain.port.SimulationLogRef
import domain.port.SimulationRunRequest
import domain.port.WorkspaceRevisionBin
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.first
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import ui.screens.simulator.ChecksState
import ui.screens.simulator.SimulatorToolLogsInput
import ui.screens.simulator.SimulatorViewModel
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SimulatorChecksViewModelTest {
    private class Sweep(
        val request: SimulationRunRequest,
        val running: () -> Boolean,
        val thread: Thread = Thread.currentThread(),
        val release: CountDownLatch = CountDownLatch(1),
        val finished: CountDownLatch = CountDownLatch(1)
    )

    @Test
    fun `condition edits keep the running sweep and input changes cancel and replace it`(@TempDir tmp: File) {
        val files = (0..2).map { File(tmp, "r$it.bin").apply { writeBytes(byteArrayOf(1, 2, 3)) } }
        val workspace = FakeProjectWorkspaceRepository(
            ProjectWorkspaceState(
                openCarId = "car", openCarFamily = EcuPlatform.ME7, binFile = files[2],
                revisions = files.mapIndexed { number, file -> WorkspaceRevisionBin(number, "R$number", number == 0, file) }
            )
        )
        val calibration = FakeCalibrationRepository().apply { updateState { it.copy(binFile = files[2]) } }
        val cases = LinkedBlockingQueue<Sweep>()
        val waiting = mutableListOf<Sweep>()
        val reference = ConditionCase(25.0, 1013.0, 3, false)
        val gateway = object : ConditionChecksGateway {
            override fun runComparison(request: SimulationRunRequest) = FakeSimulationGateway.defaultComparison(request)
            override fun heldOutAccuracy(request: SimulationRunRequest) = null
            override fun runChecks(
                request: SimulationRunRequest, camAngleColumn: String, gears: List<Int>, isActive: () -> Boolean
            ): ConditionChecks {
                val sweep = Sweep(request, isActive)
                cases.put(sweep)
                try {
                    check(sweep.release.await(30, TimeUnit.SECONDS))
                    // Deliberately return a result even on cancellation. The ViewModel guards publication.
                    return ConditionChecks(60, listOf(CheckResult(CheckId.I_TERM, true, request.injectorFlowRatio, reference)), reference)
                } finally {
                    sweep.finished.countDown()
                }
            }
        }

        fun input(reload: Int, name: String) = SimulatorToolLogsInput(
            reload, true, listOf(SimulationLogRef(name, name, 0, File(tmp, "$name.csv"), kind = LogKind.ME7LOGGER_CSV)), emptyMap()
        )
        // Hold cancelled sweeps blocked until the replacement finishes without starving a 3-core Dispatchers.Default.
        val nextThread = AtomicInteger(1)
        val workers = Executors.newFixedThreadPool(6) { task ->
            Thread(task, "sim-checks-test-${nextThread.getAndIncrement()}").apply { isDaemon = true }
        }
        val pool = workers.asCoroutineDispatcher()
        val dispatchers = object : DispatcherProvider {
            override val main = pool
            override val io = pool
            override val default = pool
        }
        val app = MxTKoin.createApplication(
            listOf(fakeMxTModule(dispatchers = dispatchers, calibration = calibration, workspace = workspace, simulator = gateway))
        )
        try {
            val context = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(app.koin, context)
            try {
                scope.get<SimulatorViewModel> { parametersOf(context) }.use { page ->
                    fun next() = assertNotNull(cases.poll(10, TimeUnit.SECONDS), "A new sweep must start").also { waiting += it }
                    val caller = Thread.currentThread()
                    page.onToolLogsChanged(input(0, "original"))
                    val original = next()
                    assertNotSame(caller, original.thread)
                    assertNotNull(page.uiState.value.comparison)
                    assertEquals(ChecksState.Running, page.uiState.value.checks)

                    page.onIatTextChanged("45")
                    page.onBaroTextChanged("850")
                    page.selectGear(4)
                    runBlocking {
                        withTimeout(10_000) {
                            page.uiState.first {
                                it.comparison?.candidateResult?.conditions?.let { c -> c.iatC == 45.0 && c.baroMbar == 850.0 && c.gear == 4 } == true
                            }
                        }
                    }
                    assertTrue(original.running())
                    assertNull(cases.poll())

                    page.onToolLogsChanged(input(1, "later"))
                    val newLog = next()
                    assertFalse(original.running())
                    assertEquals("later", newLog.request.effectiveLogs.single().id)
                    assertNull(newLog.request.iatOverrideC)
                    assertNull(newLog.request.baroOverrideMbar)
                    assertEquals(0, newLog.request.gear)

                    page.selectCandidateBin("rev-1")
                    val newBin = next()
                    assertFalse(newLog.running())
                    assertEquals("rev-1", newBin.request.candidateChoice?.id)

                    page.onInjRatioTextChanged("1.25")
                    val newInjector = next()
                    assertFalse(newBin.running())
                    newInjector.release.countDown()
                    val checks = runBlocking {
                        withTimeout(10_000) { page.uiState.first { it.checks is ChecksState.Done }.checks as ChecksState.Done }
                    }
                    assertEquals(1.25, checks.checks.results.single().worstValue)

                    for (obsolete in listOf(original, newLog, newBin)) {
                        obsolete.release.countDown()
                        assertTrue(obsolete.finished.await(10, TimeUnit.SECONDS))
                    }
                    assertEquals(checks, page.uiState.value.checks)
                }
            } finally {
                waiting.forEach { it.release.countDown() }
                scope.close()
            }
        } finally {
            app.close()
            workers.shutdownNow()
        }
    }
}
