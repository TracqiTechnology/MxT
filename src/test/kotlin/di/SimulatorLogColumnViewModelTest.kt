package di

import data.adapter.PlantSimulationGateway
import data.contract.Me7LogFileContract
import data.model.EcuPlatform
import data.project.CarContext
import domain.port.ProjectWorkspaceState
import domain.port.SimulationLogRef
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import ui.screens.simulator.SimulatorToolLogsInput
import ui.screens.simulator.SimulatorViewModel
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** Simulate reads the car’s logs under the names from Setup → Log Headers. */
@OptIn(ExperimentalCoroutinesApi::class)
class SimulatorLogColumnViewModelTest {

    @Test
    fun `the run is given the car's cam angle column and runs again when it changes`(@TempDir dir: File) = runTest {
        fun headers(cam: String) = mapOf(Me7LogFileContract.Header.INTAKE_CAM_ANGLE_HEADER to cam)
        val bin = File(dir, "car.bin").apply { writeText("car") }
        val workspace = FakeProjectWorkspaceRepository(
            ProjectWorkspaceState(openCarId = "s4", openCarFamily = EcuPlatform.ME7, binFile = bin, logHeaders = headers("cam_kw"))
        )
        val gateway = FakeSimulationGateway()
        val koin = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(
                    TestDispatcherProvider(StandardTestDispatcher(testScheduler)), FakeCalibrationRepository(),
                    workspace = workspace, simulator = gateway
                )
            )
        )
        try {
            val context = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koin.koin, context, "log-columns")
            val vm = scope.get<SimulatorViewModel> { parametersOf(context) }
            val log = SimulationLogRef("log", "sha", 0, File(dir, "r0.csv").apply { writeText("log") })
            vm.onToolLogsChanged(SimulatorToolLogsInput(0, customised = true, listOf(log), mapOf(0 to listOf(log))))
            advanceUntilIdle()
            assertEquals("cam_kw", gateway.requests.lastOrNull()?.logHeaders?.me7?.get(Me7LogFileContract.Header.INTAKE_CAM_ANGLE_HEADER))

            workspace.updateState { it.copy(logHeaders = headers("cam_b")) }
            advanceUntilIdle()
            assertEquals("cam_b", gateway.requests.lastOrNull()?.logHeaders?.me7?.get(Me7LogFileContract.Header.INTAKE_CAM_ANGLE_HEADER))
            vm.close()
            scope.close()
        } finally {
            koin.close()
        }
    }

    @Test
    fun `the same log is re-read when Setup changes RPM`(@TempDir dir: File) = runTest {
        val bin = File(dir, "car.bin").apply { writeText("car") }
        val workspace = FakeProjectWorkspaceRepository(
            ProjectWorkspaceState(openCarId = "s4", openCarFamily = EcuPlatform.ME7, binFile = bin)
        )
        val koin = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(
                    TestDispatcherProvider(StandardTestDispatcher(testScheduler)), FakeCalibrationRepository(),
                    workspace = workspace, simulator = PlantSimulationGateway()
                )
            )
        )
        try {
            val context = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koin.koin, context, "rpm-column")
            try {
                scope.get<SimulatorViewModel> { parametersOf(context) }.use { vm ->
                    val file = File(dir, "r0.csv").apply {
                        writeText(buildString {
                            appendLine("TIME,nmot,alternate_rpm,wdkba,rl_w")
                            repeat(16) { row -> appendLine("${row / 10.0},${2500 + row * 100},2500,100,120") }
                        })
                    }
                    val log = SimulationLogRef("log", "sha", 0, file)
                    vm.onToolLogsChanged(SimulatorToolLogsInput(0, customised = true, listOf(log), mapOf(0 to listOf(log))))
                    advanceUntilIdle()
                    val first = assertNotNull(vm.uiState.value.comparison, vm.uiState.value.errorMessage)
                    assertEquals(1, first.plant.summary.wotPullCount)

                    // Alternate RPM is constant across the same 16 rows, so it cannot make a pull.
                    workspace.setLogHeader(Me7LogFileContract.Header.RPM_COLUMN_HEADER, "alternate_rpm")
                    advanceUntilIdle()
                    val second = assertNotNull(vm.uiState.value.comparison, vm.uiState.value.errorMessage)
                    assertEquals(16, second.plant.summary.totalSamples)
                    assertEquals(0, second.plant.summary.wotPullCount)
                }
            } finally {
                scope.close()
            }
        } finally {
            koin.close()
        }
    }
}
