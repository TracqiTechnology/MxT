package di

import data.logs.LogKind
import data.model.EcuPlatform
import domain.model.logplotter.PlotterRun
import data.project.CarContext
import domain.model.simulator.plant.HeldOutAccuracy
import domain.port.ProjectWorkspaceState
import domain.port.SimulationLogRef
import domain.port.WorkspaceRevisionBin
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import ui.screens.simulator.AccuracyCheck
import ui.screens.simulator.SimulatorToolLogsInput
import ui.screens.simulator.SimulatorViewModel
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull

/** The check of the simulator on past revisions, as [SimulatorViewModel] asks for it and shows it. */
@OptIn(ExperimentalCoroutinesApi::class)
class SimulatorAccuracyViewModelTest {

    private val measured = HeldOutAccuracy(listOf(1, 2), 5, 61.0, 123.0, 7.5, 15.0)

    /** A car with R0 to R2, R2 open, whose R1 has another definition than the open one. */
    private fun TestScope.withSimulator(tmp: File, block: (SimulatorViewModel, FakeSimulationGateway) -> Unit) {
        val bins = (0..2).associateWith { File(tmp, "r$it.bin").apply { writeBytes(ByteArray(32) { _ -> it.toByte() }) } }
        val workspace = FakeProjectWorkspaceRepository(
            ProjectWorkspaceState(
                openCarId = "car", openCarFamily = EcuPlatform.ME7, binFile = bins.getValue(2),
                revisions = listOf(2, 1, 0).map { WorkspaceRevisionBin(number = it, name = "R$it", onTheCar = it == 1, file = bins.getValue(it), hasOpenDefinition = it != 1) }
            )
        )
        val calibration = FakeCalibrationRepository().apply { updateState { it.copy(binFile = bins.getValue(2), mapSource = bins.getValue(2)) } }
        val gateway = FakeSimulationGateway()
        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(dispatchers = TestDispatcherProvider(StandardTestDispatcher(testScheduler)), calibration = calibration, workspace = workspace, simulator = gateway))
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "accuracy")
            val vm = scope.get<SimulatorViewModel> { parametersOf(ctx) }
            block(vm, gateway)
            vm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }

    private fun ecu(tmp: File, revision: Int) = SimulationLogRef("ecu-$revision", "e$revision", revision, File(tmp, "e$revision.csv"), kind = LogKind.ME7LOGGER_CSV)
    private fun wideband(tmp: File, revision: Int) = SimulationLogRef("zt-$revision", "z$revision", revision, File(tmp, "z$revision.csv"), kind = LogKind.WIDEBAND_CSV)
    private fun logs(selected: List<SimulationLogRef>, customised: Boolean = false, vararg all: SimulationLogRef) =
        SimulatorToolLogsInput(reloads = 0, customised = customised, selectedLogs = selected, sameEcuLogsByRevision = all.groupBy { it.revision })

    @Test
    fun `the comparison is shown first and what the check found after it`(@TempDir tmp: File) = runTest {
        withSimulator(tmp) { vm, gateway ->
            var whileChecking: Any? = null
            gateway.accuracy = {
                whileChecking = vm.uiState.value.accuracy
                assertNotNull(vm.uiState.value.comparison)
                assertFalse(vm.uiState.value.isRunning)
                measured
            }
            vm.onToolLogsChanged(logs(listOf(ecu(tmp, 1)), false, ecu(tmp, 1), ecu(tmp, 0)))
            advanceUntilIdle()
            assertEquals(AccuracyCheck.Running, whileChecking)
            assertEquals(AccuracyCheck.Done(measured), vm.uiState.value.accuracy)

            gateway.accuracy = { null }
            vm.onIatTextChanged("30")
            advanceUntilIdle()
            assertEquals(AccuracyCheck.NotPossible, vm.uiState.value.accuracy)
        }
    }

    @Test
    fun `a check that fails says why and leaves the comparison, and a run that fails leaves no check running`(@TempDir tmp: File) = runTest {
        withSimulator(tmp) { vm, gateway ->
            gateway.accuracy = { error("R1.bin cannot be read") }
            vm.onToolLogsChanged(logs(listOf(ecu(tmp, 1)), false, ecu(tmp, 1), ecu(tmp, 0)))
            advanceUntilIdle()
            assertEquals(AccuracyCheck.Failed("R1.bin cannot be read"), vm.uiState.value.accuracy)
            assertNotNull(vm.uiState.value.comparison)
            assertEquals(null, vm.uiState.value.errorMessage)

            // The next run comes in during the check, so that check's result never arrives, and then fails itself.
            gateway.accuracy = {
                gateway.nextFailure = IllegalStateException("no plant")
                vm.onIatTextChanged("30")
                measured
            }
            vm.onBaroTextChanged("950")
            advanceUntilIdle()
            assertEquals("no plant", vm.uiState.value.errorMessage)
            assertEquals(AccuracyCheck.NotPossible, vm.uiState.value.accuracy)
        }
    }

    @Test
    fun `both replay halves are published with the check and dropped with a comparison they were not found for`(@TempDir tmp: File) = runTest {
        withSimulator(tmp) { vm, gateway ->
            gateway.accuracy = { measured }
            gateway.replayErrors = mapOf("wastegateDuty_pts" to 4.5) to mapOf("boost_mbar" to 88.0)
            vm.onToolLogsChanged(logs(listOf(ecu(tmp, 1)), false, ecu(tmp, 1), ecu(tmp, 0)))
            advanceUntilIdle()
            assertEquals(mapOf("wastegateDuty_pts" to 4.5), vm.uiState.value.replay?.ecu)
            assertEquals(mapOf("boost_mbar" to 88.0), vm.uiState.value.replay?.engine)

            gateway.accuracy = {
                assertEquals(null, vm.uiState.value.replay, "the last comparison's errors while this one is checked")
                error("R1.bin cannot be read")
            }
            vm.onIatTextChanged("30")
            advanceUntilIdle()
            assertEquals(AccuracyCheck.Failed("R1.bin cannot be read"), vm.uiState.value.accuracy)
            assertEquals(null, vm.uiState.value.replay)
            assertNotNull(vm.uiState.value.comparison)
        }
    }

    @Test
    fun `the run offered to the Plotter is the comparison on screen`(@TempDir tmp: File) = runTest {
        withSimulator(tmp) { vm, gateway ->
            assertEquals(null, vm.plotterRun())
            vm.onToolLogsChanged(logs(listOf(ecu(tmp, 1)), false, ecu(tmp, 1), ecu(tmp, 0)))
            advanceUntilIdle()
            val run = assertNotNull(vm.plotterRun())
            val comparison = assertNotNull(vm.uiState.value.comparison)
            assertEquals("car", run.carId)
            assertEquals(comparison.baseResult.steps.size, run.base.rowCount)
            assertEquals(comparison.candidateResult.steps.size, run.candidate.rowCount)
            assertEquals(listOf(PlotterRun.BASE_ID, PlotterRun.CANDIDATE_ID), run.tables.map { it.id })
            assertEquals(comparison.baseResult.conditions.gear.toDouble(), run.base.channel("gangi")?.values?.distinct()?.single())
            assertNotEquals(run.runId, vm.plotterRun()?.runId)

            // A run that fails leaves the comparison on screen, and that is still the one to open.
            gateway.nextFailure = IllegalStateException("no plant")
            vm.onIatTextChanged("30")
            advanceUntilIdle()
            assertNotNull(vm.uiState.value.comparison)
            assertEquals(comparison.baseResult.steps.size, vm.plotterRun()?.base?.rowCount)
        }
    }

    /** R1 is the base: R2's logs come after it, and a wideband log has no pull. */
    @Test
    fun `without two revisions to compare nothing is checked`(@TempDir tmp: File) = runTest {
        withSimulator(tmp) { vm, gateway ->
            gateway.accuracy = { error("asked although there is nothing to check") }
            vm.onToolLogsChanged(logs(listOf(ecu(tmp, 1)), false, ecu(tmp, 1), ecu(tmp, 2), wideband(tmp, 0)))
            advanceUntilIdle()
            assertNotNull(vm.uiState.value.comparison)
            assertEquals(AccuracyCheck.NotPossible, vm.uiState.value.accuracy)
        }
    }

    @Test
    fun `a log filed under another revision runs the simulator again, unless the logs were picked by hand`(@TempDir tmp: File) = runTest {
        withSimulator(tmp) { vm, gateway ->
            fun runsAfter(customised: Boolean, vararg all: SimulationLogRef): Int {
                vm.onToolLogsChanged(logs(listOf(ecu(tmp, 1)), customised, *all))
                advanceUntilIdle()
                return gateway.requests.size
            }
            assertEquals(1, runsAfter(false, ecu(tmp, 1)))
            assertEquals(2, runsAfter(false, ecu(tmp, 1), ecu(tmp, 0)))
            assertEquals(3, runsAfter(false, ecu(tmp, 1), ecu(tmp, 0), wideband(tmp, 0)))
            val picked = runsAfter(true, ecu(tmp, 1), ecu(tmp, 0))
            assertEquals(picked, runsAfter(true, ecu(tmp, 1), ecu(tmp, 0), wideband(tmp, 0)))
        }
    }

    /** The check cannot be stopped, so it starts once the typing has. */
    @Test
    fun `typing makes one check, not one for every digit`(@TempDir tmp: File) = runTest {
        withSimulator(tmp) { vm, gateway ->
            var checks = 0
            gateway.accuracy = { checks++; measured }
            vm.onToolLogsChanged(logs(listOf(ecu(tmp, 1)), false, ecu(tmp, 1), ecu(tmp, 0)))
            for (text in listOf("9", "95", "950")) {
                vm.onBaroTextChanged(text)
                advanceTimeBy(100)
            }
            advanceUntilIdle()
            assertEquals(1, checks)
            assertEquals(AccuracyCheck.Done(measured), vm.uiState.value.accuracy)
        }
    }

    @Test
    fun `only BINs that the open definition describes are offered for the check`(@TempDir tmp: File) = runTest {
        withSimulator(tmp) { vm, gateway ->
            vm.onToolLogsChanged(logs(listOf(ecu(tmp, 2)), false, ecu(tmp, 2), ecu(tmp, 1), ecu(tmp, 0)))
            advanceUntilIdle()
            val request = gateway.requests.last()
            assertEquals(mapOf(0 to "r0.bin", 2 to "r2.bin"), request.revisionBins.mapValues { it.value.file.name })
            assertEquals(true, request.useCarHistory)

            vm.onToolLogsChanged(logs(listOf(ecu(tmp, 2)), true, ecu(tmp, 2), ecu(tmp, 1), ecu(tmp, 0)))
            vm.onIatTextChanged("30")
            advanceUntilIdle()
            assertEquals(false, gateway.requests.last().useCarHistory, "logs picked by hand stand alone")
        }
    }

    @Test
    fun `a base revision with nothing but a wideband log runs on the ECU logs of another`(@TempDir tmp: File) = runTest {
        withSimulator(tmp) { vm, gateway ->
            assertEquals("rev-1", vm.uiState.value.selectedBaseId, "on the car")
            vm.onToolLogsChanged(logs(listOf(wideband(tmp, 1)), false, wideband(tmp, 1), ecu(tmp, 0)))
            advanceUntilIdle()
            assertEquals(listOf("ecu-0"), gateway.requests.last().effectiveLogs.map { it.id })
            assertEquals(listOf(0), vm.uiState.value.fallbackLogRevisions)

            vm.onToolLogsChanged(logs(listOf(wideband(tmp, 1), ecu(tmp, 1)), false, wideband(tmp, 1), ecu(tmp, 1), ecu(tmp, 0)))
            advanceUntilIdle()
            assertEquals(listOf("zt-1", "ecu-1"), gateway.requests.last().effectiveLogs.map { it.id })
            assertEquals(emptyList(), vm.uiState.value.fallbackLogRevisions)
        }
    }
}
