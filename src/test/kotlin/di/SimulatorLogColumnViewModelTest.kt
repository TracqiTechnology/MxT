package di

import data.contract.Me7LogFileContract
import data.model.EcuPlatform
import data.project.CarContext
import domain.model.simulator.ConfiguredColumnsGateway
import domain.model.simulator.plant.BinComparisonResult
import domain.model.simulator.plant.HeldOutAccuracy
import domain.port.ProjectWorkspaceState
import domain.port.SimulationGateway
import domain.port.SimulationLogRef
import domain.port.SimulationRunRequest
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

/** Simulate reads the car's logs under the cam angle column Setup → Log Headers names. */
@OptIn(ExperimentalCoroutinesApi::class)
class SimulatorLogColumnViewModelTest {

    private class Columns(private val plain: FakeSimulationGateway = FakeSimulationGateway()) :
        ConfiguredColumnsGateway, SimulationGateway by plain {
        val asked = mutableListOf<String>()

        override fun runComparison(request: SimulationRunRequest, camAngleColumn: String): BinComparisonResult {
            asked += camAngleColumn
            return runComparison(request)
        }

        override fun heldOutAccuracy(request: SimulationRunRequest, camAngleColumn: String): HeldOutAccuracy? =
            heldOutAccuracy(request)
    }

    @Test
    fun `the run is given the car's cam angle column and runs again when it changes`(@TempDir dir: File) = runTest {
        fun headers(cam: String) = mapOf(Me7LogFileContract.Header.INTAKE_CAM_ANGLE_HEADER to cam)
        val bin = File(dir, "car.bin").apply { writeText("car") }
        val workspace = FakeProjectWorkspaceRepository(
            ProjectWorkspaceState(openCarId = "s4", openCarFamily = EcuPlatform.ME7, binFile = bin, logHeaders = headers("cam_kw"))
        )
        val gateway = Columns()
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
            assertEquals("cam_kw", gateway.asked.lastOrNull())

            workspace.updateState { it.copy(logHeaders = headers("cam_b")) }
            advanceUntilIdle()
            assertEquals("cam_b", gateway.asked.lastOrNull())
            vm.close()
            scope.close()
        } finally {
            koin.close()
        }
    }
}
